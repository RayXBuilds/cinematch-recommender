package com.cinematch.library;

import com.cinematch.auth.CurrentAccount;
import com.cinematch.movie.Movie;
import com.cinematch.movie.MovieRows;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class LibraryQueries {
  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate pages;

  public LibraryQueries(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.pages = new NamedParameterJdbcTemplate(jdbc);
  }

  public record Row(Movie movie, String status, Integer stars, String body) {}

  public record Page(List<Row> items, long total, int page, int size) {}

  public record Genre(String name, long count) {}

  public record Summary(
      long watching, long watched, long rated, long minutes, Double average, List<Genre> genres) {}

  // One statement sees a single snapshot. Splitting the ordered stream preserves both
  // lists' independent ordering, including ratings of films removed from the library.
  public LibraryService.Snapshot state(String username) {
    return jdbc.query(
        """
        SELECT l.movie_id, l.status, NULL AS stars, l.updated_at
          FROM users u LEFT JOIN library_entries l ON l.user_id=u.id WHERE u.username=?
        UNION ALL
        SELECT r.movie_id, NULL, r.stars, r.updated_at
          FROM users u JOIN reviews r ON r.user_id=u.id WHERE u.username=?
        ORDER BY updated_at DESC, movie_id DESC
        """,
        rows -> {
          var entries = new ArrayList<LibraryMapper.Entry>();
          var ratings = new ArrayList<LibraryMapper.Review>();
          if (!rows.next()) throw CurrentAccount.missing();
          do {
            long id = rows.getLong("movie_id");
            if (rows.wasNull()) continue; // Existing account without library entries.
            String status = rows.getString("status");
            if (status == null) ratings.add(new LibraryMapper.Review(id, rows.getInt("stars"), ""));
            else entries.add(new LibraryMapper.Entry(id, status));
          } while (rows.next());
          return new LibraryService.Snapshot(entries, List.of(), ratings);
        },
        username, username);
  }

  public record PublicReview(String displayName, int stars, String body) {}

  List<PublicReview> publicReviews(long movie) {
    // A movie without written reviews yields one null row. Missing movies yield no rows.
    return jdbc.query(
        """
        SELECT u.display_name, r.stars, r.body FROM movies m
          LEFT JOIN (
            SELECT movie_id, user_id, updated_at FROM reviews
             WHERE movie_id=? AND body<>'' ORDER BY updated_at DESC,user_id LIMIT 20
          ) recent ON recent.movie_id=m.id
          LEFT JOIN reviews r ON r.movie_id=m.id AND r.user_id=recent.user_id
          LEFT JOIN users u ON u.id=recent.user_id
         WHERE m.id=? ORDER BY recent.updated_at DESC,recent.user_id
        """,
        rows -> {
          if (!rows.next())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这部电影暂时不在片库中");
          if (rows.getObject("stars") == null) return List.of();
          var result = new ArrayList<PublicReview>();
          do {
            result.add(new PublicReview(
                rows.getString("display_name"), rows.getInt("stars"), rows.getString("body")));
          } while (rows.next());
          return result;
        }, movie, movie);
  }

  LibraryMapper.Review review(String username, long movie) {
    return jdbc.query(
        """
        SELECT r.stars,r.body FROM users u
          LEFT JOIN reviews r ON r.user_id=u.id AND r.movie_id=? WHERE u.username=?
        """,
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          int stars = rows.getInt("stars");
          return new LibraryMapper.Review(movie, stars, rows.wasNull() ? "" : rows.getString("body"));
        }, movie, username);
  }

  Page page(String username, String tab, String query, String sort, int page, int size) {
    boolean rated = tab.equals("RATED");
    String source = rated ? "reviews" : "library_entries";
    boolean search = !query.isEmpty();
    String where = " WHERE owner.username=:username";
    if (!rated && !tab.equals("ALL")) where += " AND s.status=:tab";
    if (search) {
      where += """
           AND (LOWER(m.title) LIKE LOWER(:pattern)
             OR LOWER(m.original_title) LIKE LOWER(:pattern)
             OR LOWER(m.director) LIKE LOWER(:pattern))
          """;
    }
    // Without a keyword the count needs neither movie details nor the rating sort join.
    // For searches the window avoids evaluating the text predicates twice on normal pages.
    String from = " FROM users owner JOIN " + source + " s ON s.user_id=owner.id";
    String movieJoin = " JOIN movies m ON m.id=s.movie_id";
    String count = "(SELECT COUNT(*)" + from + (search ? movieJoin : "") + where + ")";
    if (search || sort.equals("title")) from += movieJoin;
    if (!rated && sort.equals("rating"))
      from += " LEFT JOIN reviews r ON r.user_id=s.user_id AND r.movie_id=s.movie_id";
    String sortKey = switch (sort) {
      case "rating" -> rated ? "s.stars" : "COALESCE(r.stars,0)";
      case "title" -> "m.title";
      default -> "s.updated_at";
    };
    // Carry the key to the outer query instead of numbering every matching row.
    String order = " ORDER BY sort_key " + (sort.equals("title") ? "ASC" : "DESC")
        + ",hit_id " + (sort.equals("recent") ? "DESC" : "ASC");
    String keys = "SELECT s.movie_id AS hit_id,s.user_id,"
        + (search ? "COUNT(*) OVER() AS total," : "")
        + (rated ? "" : "s.status,") + sortKey + " AS sort_key"
        + from + where + order + " LIMIT :size OFFSET :offset";
    // When a search page is empty, only a later page could have matches elsewhere.
    // Resolve that case within the same SQL snapshot as the account and page.
    String totalColumn = count;
    if (search) totalColumn = page == 1 ? "k.total" : "COALESCE(k.total," + count + ")";
    var params = Map.of("username", username, "tab", tab, "pattern", "%" + query + "%",
        "size", size, "offset", (page - 1) * size);
    // Preserve a row for an empty page, but never for a missing account.
    // The library branch already has status. Only ratings can outlive their library entry.
    String status = rated ? "l.status" : "k.status";
    String entryJoin = rated
        ? " LEFT JOIN library_entries l ON l.user_id=k.user_id AND l.movie_id=k.hit_id" : "";
    return pages.query(
        "SELECT m.*," + status + ",r.stars,r.body," + totalColumn + " AS total FROM users u"
            + " LEFT JOIN (" + keys + ") k ON k.user_id=u.id"
            + " LEFT JOIN movies m ON m.id=k.hit_id"
            + entryJoin
            + " LEFT JOIN reviews r ON r.user_id=k.user_id AND r.movie_id=k.hit_id"
            + " WHERE u.username=:username" + order, params,
        rows -> {
          var items = new ArrayList<Row>();
          long total = 0;
          if (!rows.next()) throw CurrentAccount.missing();
          do {
            total = rows.getLong("total");
            if (rows.getObject("id") == null) break;
            items.add(new Row(MovieRows.read(rows), rows.getString("status"),
                rows.getObject("stars", Integer.class), rows.getString("body")));
          } while (rows.next());
          return new Page(items, total, page, size);
        });
  }

  Summary summary(String username) {
    // One aggregate row even for an empty library. Only watched films need metadata.
    return jdbc.query(
        """
        SELECT (SELECT COUNT(*) FROM library_entries WHERE user_id=u.id AND status='WATCHLIST') AS watching,
               COUNT(r.movie_id) AS rated, AVG(CAST(r.stars AS DOUBLE)) AS mean_stars,
               NULL AS runtime, NULL AS genres
          FROM users u LEFT JOIN reviews r ON r.user_id=u.id WHERE u.username=? GROUP BY u.id
        UNION ALL
        SELECT NULL, NULL, NULL, m.runtime, m.genres FROM users u
          JOIN library_entries l ON l.user_id=u.id JOIN movies m ON m.id=l.movie_id
         WHERE u.username=? AND l.status='WATCHED'
        """,
        rows -> {
          long watching = 0, watched = 0, rated = 0, minutes = 0;
          Double average = null;
          Map<String, Long> genres = new HashMap<>();
          if (!rows.next()) throw CurrentAccount.missing();
          do {
            if (rows.getObject("rated") != null) {
              watching = rows.getLong("watching");
              rated = rows.getLong("rated");
              average = rows.getObject("mean_stars", Double.class);
            } else {
              watched++;
              minutes += rows.getLong("runtime");
              for (String genre : rows.getString("genres").split(","))
                genres.merge(genre, 1L, Long::sum);
            }
          } while (rows.next());
          var top = genres.entrySet().stream()
              .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                  .thenComparing(Map.Entry.comparingByKey()))
              .limit(5)
              .map(e -> new Genre(e.getKey(), e.getValue()))
              .toList();
          return new Summary(watching, watched, rated, minutes, average, top);
        }, username, username);
  }
}
