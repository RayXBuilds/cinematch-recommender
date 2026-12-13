package com.cinematch.library;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.movie.RecommendationObservation;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:library_work;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.recommender.train="
    })
class LibraryServiceTest {
  @Autowired LibraryService library;
  @Autowired RecommendationObservation observations;
  @Autowired JdbcTemplate jdbc;

  private long account() {
    String name = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO users(username,display_name,password_hash) VALUES(?,'影迷','fixture')", name);
    return jdbc.queryForObject("SELECT id FROM users WHERE username=?", Long.class, name);
  }

  private void run(String id, long user, Instant exposure, long... movies) {
    jdbc.update(
        "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment)"
            + " VALUES(?,?,'test','balanced','sparse')",
        id,
        user);
    for (int i = 0; i < movies.length; i++)
      jdbc.update(
          "INSERT INTO recommendation_observations(run_id,movie_id,position,exposed_at,exposure_user_id)"
              + " VALUES(?,?,?,?,?)",
          id,
          movies[i],
          i + 1,
          exposure == null ? null : Timestamp.from(exposure),
          exposure == null ? null : user);
  }

  private List<Long> saved(String run) {
    return jdbc.queryForList(
        "SELECT movie_id FROM recommendation_observations WHERE run_id=? AND saved_at IS NOT NULL"
            + " ORDER BY movie_id",
        Long.class,
        run);
  }

  @Test
  void attributionRequiresMatchingOwnersOnBothTheRunAndCard() {
    long user = account();
    long other = account();
    run("owned", user, Instant.now().minusSeconds(60), 1, 2);
    run("wrong-owner", other, Instant.now(), 1, 2);
    jdbc.update("UPDATE recommendation_observations SET exposure_user_id=? WHERE run_id='wrong-owner'", user);
    library.batch(user, List.of(1L, 2L), "WATCHLIST");
    library.review(user, 1, 5, "");
    assertEquals(List.of(1L, 2L), saved("owned"));
    assertTrue(saved("wrong-owner").isEmpty());
    assertEquals("owned", jdbc.queryForObject("SELECT run_id FROM recommendation_observations"
        + " WHERE run_id IN ('owned','wrong-owner') AND rated_at IS NOT NULL", String.class));
  }

  @Test
  void batchAttributesOnlyTheOwnersLatestRecentExposureForEachMovie() {
    long user = account();
    Instant now = Instant.now();
    run("previous", user, now.minusSeconds(120), 1, 2, 3, 7);
    run("recent", user, now.minusSeconds(60), 1, 3);
    run("other", account(), now, 1, 2, 3);
    run("expired", user, now.minus(Duration.ofDays(8)), 4);
    run("unseen", user, null, 2, 5);
    run("paused", user, now, 6);
    assertEquals(5, library.batch(user, List.of(1L, 2L, 3L, 4L, 5L, 2L), "WATCHLIST"));
    assertEquals(List.of(1L, 3L), saved("recent"));
    assertEquals(List.of(2L), saved("previous"));
    for (var run : List.of("other", "expired", "unseen")) assertTrue(saved(run).isEmpty());
    observations.setting(jdbc.queryForObject("SELECT username FROM users WHERE id=?", String.class, user), false);
    library.batch(user, List.of(6L), "WATCHED");
    assertTrue(saved("paused").isEmpty());
  }

  @Test
  void undoUsesLastStatusIncludingRemovalAndNeverAttributesSaves() {
    long user = account();
    library.batch(user, List.of(1L, 2L), "WATCHLIST");
    run("undo", user, Instant.now(), 1, 2, 3);
    var restore =
        List.of(
            new LibraryMapper.Entry(1, null),
            new LibraryMapper.Entry(2, "WATCHED"),
            new LibraryMapper.Entry(3, "WATCHLIST"),
            new LibraryMapper.Entry(1, "WATCHED"),
            new LibraryMapper.Entry(2, null));
    var invalid = new ArrayList<>(restore);
    invalid.add(new LibraryMapper.Entry(999999, null));
    var before = library.snapshot(user);
    assertThrows(ResponseStatusException.class, () -> library.restore(user, invalid));
    assertEquals(before, library.snapshot(user));
    library.restore(user, restore);
    assertEquals(
        Set.of(new LibraryMapper.Entry(1, "WATCHED"), new LibraryMapper.Entry(3, "WATCHLIST")),
        Set.copyOf(library.snapshot(user).entries()));
    library.review(user, 2, 5, "  好看  ");
    assertTrue(library.snapshot(user).entries().contains(new LibraryMapper.Entry(2, "WATCHED")));
    assertEquals("好看", library.snapshot(user).reviews().getFirst().body());
    assertEquals(
        5,
        jdbc.queryForObject(
            "SELECT rating_stars FROM recommendation_observations WHERE run_id='undo' AND movie_id=2",
            Integer.class));
    assertTrue(saved("undo").isEmpty());
  }

  @Test
  void hundredMovieBatchUsesBoundedSqlAndKeepsUnlistedHistoryEditable() {
    long user = account();
    jdbc.update(
        "INSERT INTO movies(id,title,original_title,release_year,genres,runtime,director,country,"
            + "synopsis,poster_url,backdrop_url)"
            + " SELECT x,'电影','film',2020,'剧情',120,'导演','中国','简介','poster','backdrop'"
            + " FROM SYSTEM_RANGE(1000,1099) AS ids(x)");
    var ids = LongStream.range(1000, 1100).boxed().toList();
    library.save(user, 1000, "WATCHLIST");
    jdbc.update("UPDATE movies SET listed=FALSE WHERE id=1000");
    run("bulk", user, Instant.now(), 1000);
    jdbc.execute("SET QUERY_STATISTICS FALSE");
    jdbc.execute("SET QUERY_STATISTICS TRUE");
    assertEquals(100, library.batch(user, ids, "WATCHED"));
    assertEquals(5, statements());
    assertEquals(List.of(1000L), saved("bulk"));
    var entries = library.snapshot(user).entries();
    assertEquals(100, entries.size());
    assertTrue(entries.stream().allMatch(e -> e.status().equals("WATCHED")));
    jdbc.execute("SET QUERY_STATISTICS FALSE");
    jdbc.execute("SET QUERY_STATISTICS TRUE");
    library.batch(user, ids, "REMOVE");
    assertEquals(2, statements());
    assertTrue(library.snapshot(user).entries().isEmpty());
  }

  private long statements() {
    return jdbc.queryForObject(
        "SELECT SUM(execution_count) FROM information_schema.query_statistics"
            + " WHERE UPPER(sql_statement) REGEXP '^(SELECT|INSERT|DELETE|UPDATE)'",
        Long.class);
  }
}
