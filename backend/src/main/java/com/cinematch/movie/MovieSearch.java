package com.cinematch.movie;

import com.cinematch.catalog.CatalogRevision;
import java.time.Duration;
import java.util.*;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.*;
import org.springframework.transaction.event.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Catalog search has no session-dependent fields. Hidden titles always bypass the public cache. */
@Service
public class MovieSearch {
  public record Query(
      String q, String genre, String sort, int page, int size, int yearFrom, int yearTo, int maxRuntime) {
    public Query {
      q = q.strip();
    }

    int offset() {
      return (page - 1) * size;
    }

    String order() {
      return switch (sort) {
        case "popular" -> "rating_count DESC, rating DESC, id ASC";
        case "rating" -> "rating DESC, rating_count DESC, id ASC";
        case "recent" -> "release_year DESC, rating DESC, id ASC";
        default -> throw new IllegalArgumentException("未知的电影排序");
      };
    }
  }

  public record Page(List<Movie> items, long total, int page, int size) {
    public Page {
      items = List.copyOf(items);
    }
  }

  private final JdbcTemplate jdbc;
  private final TransactionTemplate read;
  private final CatalogReads<Query, Page> pages =
      new CatalogReads<>(64, Duration.ofSeconds(30).toNanos(), System::nanoTime);

  public MovieSearch(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    read = new TransactionTemplate(transactions);
    read.setReadOnly(true);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.setTimeout(10);
  }

  public Page search(Query query) {
    // Never publish a result that could include a caller's uncommitted changes.
    if (TransactionSynchronizationManager.isActualTransactionActive()) return fetch(query, true);
    return pages.get(query, () -> readPage(query, true));
  }

  public Page unlisted(String q, int page) {
    var query = new Query(q, "", "recent", page, 12, 0, 0, 0);
    return readPage(query, false);
  }

  private Page readPage(Query query, boolean listed) {
    try {
      return read.execute(status -> fetch(query, listed));
    } catch (CannotCreateTransactionException | DataAccessResourceFailureException
        | QueryTimeoutException | TransactionTimedOutException ex) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "片库暂时不可用，请稍后重试", ex);
    }
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void invalidate(CatalogRevision.Changed event) {
    pages.clear();
  }

  private Page fetch(Query query, boolean listed) {
    StringBuilder where = new StringBuilder(" WHERE listed=?");
    List<Object> args = new ArrayList<>();
    args.add(listed);
    boolean keyword = !query.q().isEmpty();
    if (keyword) {
      where.append(" AND (LOWER(title) LIKE CONCAT('%',LOWER(?),'%')")
          .append(" OR LOWER(original_title) LIKE CONCAT('%',LOWER(?),'%')")
          .append(" OR LOWER(director) LIKE CONCAT('%',LOWER(?),'%'))");
      args.addAll(Collections.nCopies(3, query.q()));
    }
    if (!query.genre().isEmpty()) {
      where.append(" AND CONCAT(',',genres,',') LIKE CONCAT('%,',?,',%')");
      args.add(query.genre());
    }
    if (query.yearFrom() > 0) {
      where.append(" AND release_year>=?");
      args.add(query.yearFrom());
    }
    if (query.yearTo() > 0) {
      where.append(" AND release_year<=?");
      args.add(query.yearTo());
    }
    if (query.maxRuntime() > 0) {
      where.append(" AND runtime>0 AND runtime<=?");
      args.add(query.maxRuntime());
    }

    String order = " ORDER BY " + query.order();
    var params = new ArrayList<>(args);
    params.add(query.size());
    params.add(query.offset());
    List<Movie> items;
    if (keyword || !listed) {
      // Substrings and sparse hidden lists can scan the entire browse index. Keep text columns
      // out of the window, then read only this page by primary key.
      String sql =
          "SELECT m.*, hit.total FROM (SELECT /*+ NO_ORDER_INDEX(movies) */ id AS hit_id,"
              + " COUNT(*) OVER() AS total FROM movies" + where + order
              + " LIMIT ? OFFSET ?) hit JOIN movies m ON m.id=hit.hit_id" + order;
      record Match(Movie movie, long total) {}
      var matches =
          jdbc.query(sql, (r, i) -> new Match(MovieRows.read(r), r.getLong("total")), params.toArray());
      if (!matches.isEmpty())
        return new Page(matches.stream().map(Match::movie).toList(), matches.getFirst().total(),
            query.page(), query.size());
      items = List.of();
    } else {
      items = jdbc.query(
          "SELECT " + MovieMapper.COLUMNS + " FROM movies" + where + order + " LIMIT ? OFFSET ?",
          (r, i) -> MovieRows.read(r), params.toArray());
    }
    // A non-empty short page determines its exact total. An empty deep page does not.
    long total =
        items.size() < query.size() && (query.page() == 1 || !items.isEmpty())
            ? query.offset() + items.size()
            : jdbc.queryForObject("SELECT COUNT(*) FROM movies" + where, Long.class, args.toArray());
    return new Page(items, total, query.page(), query.size());
  }
}
