package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import com.zaxxer.hikari.metrics.MetricsTrackerFactory;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;

class DatabasePerformanceTest {
  @Test
  void exhaustedPoolCountsTimeoutAsAcquisitionButNotUsage() throws Exception {
    try (var pool = new HikariDataSource()) {
      pool.setJdbcUrl("jdbc:h2:mem:pool_timeouts");
      pool.setMaximumPoolSize(1);
      pool.setConnectionTimeout(250);
      var metrics = new DatabasePerformance(pool);
      metrics.afterSingletonsInstantiated();
      try (var held = pool.getConnection()) {
        assertEquals(1, metrics.snapshot().pool().active());
        assertThrows(SQLTransientConnectionException.class, pool::getConnection);
        var snapshot = metrics.snapshot();
        assertEquals(1, snapshot.timeouts());
        assertEquals(2, snapshot.acquisition().count());
        assertTrue(snapshot.acquisition().p95Ms() > 0);
        assertEquals(0, snapshot.usage().count());
      }
      assertEquals(1, metrics.snapshot().usage().count());
      assertEquals(0, metrics.snapshot().pool().active());
    }
  }

  @Test
  void respectsAnExistingTracker() {
    try (var pool = new HikariDataSource()) {
      MetricsTrackerFactory tracker = (name, stats) -> new IMetricsTracker() {};
      pool.setMetricsTrackerFactory(tracker);
      var metrics = new DatabasePerformance(pool);
      metrics.afterSingletonsInstantiated();
      assertFalse(metrics.snapshot().tracking());
      assertSame(tracker, pool.getMetricsTrackerFactory());
    }
  }

  @Test
  void distinguishesSubMillisecondWaitsFromRoundedZeroUsage() {
    var latency = new LatencyHistogram();
    assertEquals(new LatencyHistogram.Timing(0, 0, 0, 0), latency.snapshot());
    for (int i = 0; i < 18; i++) latency.add(0);
    latency.add(25_001);
    latency.add(1_000_000);
    assertEquals(new LatencyHistogram.Timing(20, 0.051, 0.05, 1), latency.snapshot());
  }
}
