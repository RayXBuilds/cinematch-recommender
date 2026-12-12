package com.cinematch.recommender;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class ModelRegistryLeaseTest {
  private Connection keeper;
  private JdbcTemplate jdbc;
  private TransactionTemplate transactions;
  private final TrainingData data = mock(TrainingData.class);

  @BeforeEach
  void setup() throws Exception {
    var db = new DriverManagerDataSource(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    keeper = db.getConnection();
    Flyway.configure().dataSource(db).locations("classpath:db/migration", "classpath:db/h2")
        .load().migrate();
    jdbc = new JdbcTemplate(db);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(db));
    when(data.datasets()).thenReturn(
        List.of(new TrainingData.Dataset("local", 25, 5, 5, 5, true, "")));
  }

  @AfterEach
  void close() throws Exception {
    keeper.close();
  }

  private ModelRegistry registry() {
    return new ModelRegistry(jdbc, data, transactions, "", false);
  }

  @Test
  void simultaneousReservationsHaveOneWinner() throws Exception {
    var gate = new CyclicBarrier(2);
    Callable<Integer> caller = () -> {
      var lease = new TrainingLease(jdbc, transactions);
      gate.await(5, SECONDS);
      try {
        lease.reserve(UUID.randomUUID().toString(), "local", "{}");
        return 202;
      } catch (ResponseStatusException ex) {
        return ex.getStatusCode().value();
      }
    };
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(caller);
      var b = pool.submit(caller);
      assertEquals(Set.of(202, 409), Set.of(a.get(10, SECONDS), b.get(10, SECONDS)));
    }
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM recommendation_models", Integer.class));
  }

  @Test
  void anotherInstanceStartingPreservesLiveRunAndActivationIsAtomic() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var mappings = new ArrayList<TrainingData.Mapping>();
    // The first batch references movies removed between snapshot creation and activation.
    for (long id = 1_000_000; id < 1_000_128; id++)
      mappings.add(new TrainingData.Mapping(id, id, "removed", 2000, "", "", "site-movie-id"));
    mappings.addAll(jdbc.query(
        "SELECT id,title,release_year FROM movies ORDER BY id LIMIT 5",
        (r, n) -> new TrainingData.Mapping(
            r.getLong(1), r.getLong(1), r.getString(2), r.getInt(3), "", "", "site-movie-id")));
    var ratings = new ArrayList<AlsModel.Rating>();
    for (long user = 1; user <= 5; user++)
      for (var movie : mappings) ratings.add(new AlsModel.Rating(user, movie.itemId(), 4, 0));
    when(data.load(eq("local"), anyString())).thenAnswer(invocation -> {
      started.countDown();
      if (!release.await(10, SECONDS)) throw new TimeoutException();
      return new TrainingData.Input(ratings, mappings, Map.of());
    });
    var owner = registry();
    var other = new ModelRegistry(jdbc, data, transactions, "local", true);
    try {
      owner.recover();
      var parameters = new AlsModel.Parameters(2, 1, .1, 42);
      String id = owner.start("local", parameters, true);
      assertTrue(started.await(5, SECONDS));
      other.recover();
      other.run(null);
      assertEquals("RUNNING", status(id));
      var error = assertThrows(ResponseStatusException.class,
          () -> other.start("local", parameters, false));
      assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
      jdbc.update("UPDATE recommendation_models SET lease_until="
          + "TIMESTAMPADD(SECOND,10,CURRENT_TIMESTAMP(3)) WHERE id=?", id);
      owner.heartbeat();
      assertEquals(1, jdbc.queryForObject(
          "SELECT COUNT(*) FROM recommendation_models WHERE id=?"
              + " AND lease_until>TIMESTAMPADD(SECOND,60,CURRENT_TIMESTAMP(3))", Integer.class, id));
      release.countDown();
      long deadline = System.nanoTime() + SECONDS.toNanos(5);
      while (status(id).equals("RUNNING") && System.nanoTime() < deadline) Thread.sleep(10);
      assertEquals("READY", status(id));
      assertEquals(id, other.active().id());
      // The summary is a training snapshot, including items removed before activation.
      assertEquals(
          Map.of("oneToFour", 0, "fiveToNine", mappings.size(), "tenToNineteen", 0,
              "twentyPlus", 0, "median", 5.0),
          other.list().getFirst().summary().get("mappedSupport"));
      assertNull(jdbc.queryForObject("SELECT lease_until FROM recommendation_models WHERE id=?",
          java.sql.Timestamp.class, id));
    } finally {
      release.countDown();
      owner.stop();
      other.stop();
    }
  }

  @Test
  void olderSummariesAreReadWithoutInventingRatingCounts() {
    jdbc.update("INSERT INTO recommendation_models"
        + "(id,dataset,status,parameters_json,summary_json) VALUES('legacy','local','READY',?,?)",
        "{\"rank\":2,\"iterations\":1,\"regularization\":0.1,\"seed\":42}", "{\"mappedItems\":8}");
    var reader = registry();
    try {
      assertEquals(Map.of("mappedItems", 8), reader.list().getFirst().summary());
    } finally {
      reader.stop();
    }
  }

  @Test
  void startupStillReportsMissingDatasetsAndFullRegistry() {
    var missing = new ModelRegistry(jdbc, data, transactions, "unknown", false);
    var full = new ModelRegistry(jdbc, data, transactions, "local", false);
    try {
      assertEquals(HttpStatus.BAD_REQUEST,
          assertThrows(ResponseStatusException.class, () -> missing.run(null)).getStatusCode());
      for (int i = 0; i < 10; i++)
        jdbc.update("INSERT INTO recommendation_models(id,dataset,status,parameters_json)"
            + " VALUES(?,'local','FAILED','{}')", "old-" + i);
      assertEquals(HttpStatus.CONFLICT,
          assertThrows(ResponseStatusException.class, () -> full.run(null)).getStatusCode());
    } finally {
      missing.stop();
      full.stop();
    }
  }

  @Test
  void lostLeaseCannotRenewPublishOrOverwriteReplacement() {
    var owner = new TrainingLease(jdbc, transactions);
    var other = new TrainingLease(jdbc, transactions);
    owner.reserve("old", "local", "{}");
    owner.begin("old");
    expire("old");
    assertThrows(IllegalStateException.class, () -> owner.complete("old", "{}", "{}", "[]"));
    other.reserve("new", "local", "{}");
    owner.heartbeat("old");
    assertThrows(IllegalStateException.class, () -> owner.progress("old", 1));
    assertThrows(IllegalStateException.class, () -> owner.complete("old", "{}", "{}", "[]"));
    owner.fail("old", "late failure");
    assertEquals("FAILED", status("old"));
    assertNotEquals("late failure", jdbc.queryForObject(
        "SELECT error_message FROM recommendation_models WHERE id='old'", String.class));
    assertEquals("QUEUED", status("new"));
    other.begin("new");
    other.complete("new", "{}", "{}", "[]");
    other.fail("new", "late failure");
    assertEquals("READY", status("new"));
  }

  @Test
  void heartbeatRecoversExpiredQueueAndStartupRecoversOnlyOrphans() {
    jdbc.update("INSERT INTO recommendation_models(id,dataset,status,parameters_json)"
        + " VALUES('old','local','RUNNING','{}'),('ready','local','READY','{}')");
    var registry = registry();
    try {
      registry.recover();
      assertEquals("FAILED", status("old"));
      assertEquals("READY", status("ready"));
      var lease = new TrainingLease(jdbc, transactions);
      lease.reserve("pending", "local", "{}");
      expire("pending");
      lease.heartbeat("pending");
      assertEquals("FAILED", status("pending"));
      assertThrows(IllegalStateException.class, () -> lease.begin("pending"));
    } finally {
      registry.stop();
    }
  }

  @Test
  void rejectedWorkerDoesNotLeaveAQueuedRun() {
    var registry = registry();
    registry.stop();
    var error = assertThrows(ResponseStatusException.class,
        () -> registry.start("local", AlsModel.Parameters.defaults(), false));
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
    assertEquals("FAILED", registry.list().getFirst().status());
    new TrainingLease(jdbc, transactions).reserve("replacement", "local", "{}");
  }

  private String status(String id) {
    return jdbc.queryForObject(
        "SELECT status FROM recommendation_models WHERE id=?", String.class, id);
  }

  private void expire(String id) {
    jdbc.update("UPDATE recommendation_models SET lease_until="
        + "TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(3)) WHERE id=?", id);
  }
}
