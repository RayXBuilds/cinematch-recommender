package com.cinematch.collection;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:collection_work;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.recommender.train="
    })
class CollectionServiceTest {
  @Autowired CollectionService service;
  @Autowired JdbcTemplate jdbc;
  long user;
  String id;
  String username;

  @BeforeEach
  void createShelf() {
    username = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO users(username,display_name,password_hash) VALUES(?,'影迷','fixture')",
        username);
    user = jdbc.queryForObject("SELECT id FROM users WHERE username=?", Long.class, username);
    id = service.create(username, "测试片单", "", List.of()).id();
  }

  private List<Long> ordered() {
    return jdbc.queryForList(
        "SELECT movie_id FROM collection_movies WHERE collection_id=? ORDER BY position,movie_id",
        Long.class,
        id);
  }

  private void resetStats() {
    jdbc.execute("SET QUERY_STATISTICS FALSE");
    jdbc.execute("SET QUERY_STATISTICS TRUE");
  }

  private record Work(long calls, long rows) {}

  private Work work(String pattern) {
    return jdbc.queryForObject(
        "SELECT COALESCE(SUM(execution_count),0), COALESCE(SUM(cumulative_row_count),0)"
            + " FROM information_schema.query_statistics WHERE UPPER(sql_statement) LIKE ?"
            + " AND UPPER(sql_statement) NOT LIKE '%INFORMATION_SCHEMA%'",
        (r, n) -> new Work(r.getLong(1), r.getLong(2)),
        pattern);
  }

  @Test
  void choicesSkipContentsAndRetryingASavedNoteDoesNotTouchTheShelf() {
    service.add(user, id, List.of(1L));
    service.note(user, id, 1L, "记录", "");
    resetStats();
    service.choices(username);
    assertEquals(new Work(1, 1), work("SELECT %"));
    assertEquals(0, work("SELECT %COLLECTION_MOVIES%").calls());
    service.note(user, id, 1L, "记录", "");
    assertEquals(0, work("UPDATE %").calls());
  }

  @Test
  void pageReadsOnlyOneResultSetAndExportReadsMetadataOnce() {
    service.add(user, id, List.of(3L, 1L, 2L));
    service.create(username, "另一张片单", "", List.of());
    resetStats();
    var result = service.page(username, id, 1, 2);
    assertEquals(id, result.collection().id());
    assertEquals(3, result.total());
    assertEquals(List.of(3L, 1L), result.items().stream().map(i -> i.movie().id()).toList());
    assertEquals(new Work(1, 2), work("SELECT %"));

    resetStats();
    var overflow = service.page(username, id, 10000, 24);
    assertEquals(result.collection(), overflow.collection());
    assertTrue(overflow.items().isEmpty());
    assertEquals(new Work(1, 1), work("SELECT %"));

    resetStats();
    var export = service.export(username, id);
    assertEquals(result.collection(), export.collection());
    assertEquals(3, export.items().size());
    assertEquals(new Work(2, 4), work("SELECT %"));
  }

  @Test
  void batchPreservesOrderRejectsMissingMoviesAndRespectsOwnership() {
    service.add(user, id, List.of(4L, 2L, 4L));
    service.note(user, id, 2L, "保留备注", "");
    service.add(user, id, List.of(2L, 3L, 1L, 3L));
    service.add(user, id, List.of(1L, 2L));
    assertEquals(List.of(4L, 2L, 3L, 1L), ordered());
    assertEquals("保留备注", service.export(username, id).items().get(1).note());
    var invalid =
        assertThrows(
            ResponseStatusException.class,
            () -> service.add(user, id, List.of(4L, 5L, 999999L)));
    assertEquals(HttpStatus.NOT_FOUND, invalid.getStatusCode());
    assertThrows(ResponseStatusException.class, () -> service.add(user + 1, id, List.of(5L)));
    assertThrows(ResponseStatusException.class, () -> service.move(user + 1, id, 2, "up"));
    assertThrows(ResponseStatusException.class, () -> service.move(user, id, 5, "down"));
    assertEquals(List.of(4L, 2L, 3L, 1L), ordered());
  }

  @Test
  void fullShelfUsesOneInsertPerBatchAndOnlyTwoPositionWritesPerMove() {
    jdbc.update(
        "INSERT INTO movies(id,title,original_title,release_year,genres,runtime,director,country,"
            + "synopsis,poster_url,backdrop_url)"
            + " SELECT x,'电影','film',2020,'剧情',120,'导演','中国','简介','poster','backdrop'"
            + " FROM SYSTEM_RANGE(1000,2000) AS ids(x)");
    var movies = LongStream.range(1000, 2000).boxed().toList();
    resetStats();
    service.add(user, id, movies.subList(0, 100));
    assertEquals(new Work(1, 100), work("INSERT INTO COLLECTION_MOVIES%"));
    assertTrue(work("SELECT %").calls() <= 3);
    for (int i = 100; i < movies.size(); i += 100) service.add(user, id, movies.subList(i, i + 100));
    service.add(user, id, List.of(1000L, 1001L));
    var full =
        assertThrows(
            ResponseStatusException.class, () -> service.add(user, id, List.of(1000L, 2000L)));
    assertEquals(HttpStatus.BAD_REQUEST, full.getStatusCode());
    assertEquals(movies, ordered());

    resetStats();
    service.move(user, id, 1500, "up");
    assertEquals(new Work(1, 2), work("UPDATE COLLECTION_MOVIES%"));
    assertEquals(2, work("SELECT % FROM COLLECTION_MOVIES %").rows());
    var expected = new ArrayList<>(movies);
    Collections.swap(expected, 499, 500);
    assertEquals(expected, ordered());
  }

  @Test
  void moveSkipsGapsAndStopsAtBothEnds() {
    service.add(user, id, List.of(4L, 3L, 2L, 1L));
    service.remove(user, id, 3);
    service.move(user, id, 2, "up");
    assertEquals(List.of(2L, 4L, 1L), ordered());
    service.move(user, id, 2, "down");
    assertEquals(List.of(4L, 2L, 1L), ordered());
    resetStats();
    service.move(user, id, 4, "up");
    service.move(user, id, 1, "down");
    assertEquals(0, work("UPDATE %").calls());
    service.add(user, id, List.of(3L));
    assertEquals(List.of(4L, 2L, 1L, 3L), ordered());
  }

  @Test
  void concurrentMovesOfTheSameMovieAdvanceTwoPlaces() throws Exception {
    service.add(user, id, List.of(1L, 2L, 3L, 4L));
    var start = new CountDownLatch(1);
    Callable<Void> move =
        () -> {
          start.await();
          service.move(user, id, 4, "up");
          return null;
        };
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = pool.submit(move);
      var second = pool.submit(move);
      start.countDown();
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }
    assertEquals(List.of(1L, 4L, 2L, 3L), ordered());
  }
}
