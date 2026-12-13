package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class ObservationRetentionTest {
  @Test
  void failedBatchCanBeRetriedWithoutRollingBackEarlierDeletes() {
    var config = new HikariConfig();
    config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
    config.setMaximumPoolSize(1);
    config.setAutoCommit(false);
    try (var pool = new HikariDataSource(config)) {
      var jdbc = new JdbcTemplate(pool);
      var manager = new JdbcTransactionManager(pool);
      var tx = new TransactionTemplate(manager);
      var retention = new ObservationRetention(jdbc, manager);
      tx.executeWithoutResult(status -> {
        jdbc.execute("CREATE TABLE recommendation_runs(id VARCHAR(36) PRIMARY KEY, created_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE blocker(run_id VARCHAR(36) REFERENCES recommendation_runs(id))");
        jdbc.update("INSERT INTO recommendation_runs SELECT 'a' || x, DATE '2001-01-01'"
            + " FROM SYSTEM_RANGE(1,100)");
        jdbc.update("INSERT INTO recommendation_runs VALUES('b', DATE '2001-01-02')");
        jdbc.update("INSERT INTO blocker VALUES('b')");
      });
      assertThrows(DataIntegrityViolationException.class, retention::prune);
      assertEquals("b", jdbc.queryForObject("SELECT id FROM recommendation_runs", String.class));
      tx.executeWithoutResult(status -> jdbc.update("DELETE FROM blocker"));
      retention.prune();
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM recommendation_runs", Integer.class));
    }
  }
}
