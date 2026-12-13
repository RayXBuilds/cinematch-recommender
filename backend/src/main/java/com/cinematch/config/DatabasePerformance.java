package com.cinematch.config;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Process-wide measurements include filters and background work. No SQL or connection labels. */
@Component
public final class DatabasePerformance
    implements SmartInitializingSingleton, TransactionExecutionListener {
  private final @Nullable HikariDataSource pool;
  private final LatencyHistogram acquisition = new LatencyHistogram();
  private final LatencyHistogram usage = new LatencyHistogram();
  private final LatencyHistogram transactions = new LatencyHistogram();
  private boolean tracking;
  private long timeouts, rollbacks;

  public DatabasePerformance(DataSource source) {
    pool = source instanceof HikariDataSource hikari ? hikari : null;
  }

  @Override
  public void afterSingletonsInstantiated() {
    if (pool == null || pool.getMetricRegistry() != null || pool.getMetricsTrackerFactory() != null)
      return;
    pool.setMetricsTrackerFactory((name, stats) -> new IMetricsTracker() {
      @Override
      public void recordConnectionAcquiredNanos(long nanos) {
        // Hikari also reports the wait for unsuccessful acquisitions here.
        synchronized (DatabasePerformance.this) {
          acquisition.add(nanos);
        }
      }

      @Override
      public void recordConnectionUsageMillis(long millis) {
        synchronized (DatabasePerformance.this) {
          usage.add(TimeUnit.MILLISECONDS.toNanos(millis));
        }
      }

      @Override
      public void recordConnectionTimeout() {
        synchronized (DatabasePerformance.this) {
          timeouts++;
        }
      }
    });
    tracking = true;
  }

  @Override
  public void afterBegin(TransactionExecution tx, @Nullable Throwable failure) {
    if (failure != null || !tx.isNewTransaction() || tx.isNested()
        || !TransactionSynchronizationManager.isSynchronizationActive()) return;
    long start = System.nanoTime();
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        long elapsed = System.nanoTime() - start;
        synchronized (DatabasePerformance.this) {
          transactions.add(elapsed);
          if (status == STATUS_ROLLED_BACK) rollbacks++;
        }
      }
    });
  }

  public record Pool(int active, int idle, int maximum, int waiting) {}

  public record Snapshot(
      @Nullable Pool pool, boolean tracking, long timeouts, long rollbacks,
      LatencyHistogram.Timing acquisition, LatencyHistogram.Timing usage,
      LatencyHistogram.Timing transactions) {}

  public synchronized Snapshot snapshot() {
    Pool current = null;
    if (pool != null && pool.getHikariPoolMXBean() != null) {
      var bean = pool.getHikariPoolMXBean();
      current = new Pool(bean.getActiveConnections(), bean.getIdleConnections(),
          pool.getMaximumPoolSize(), bean.getThreadsAwaitingConnection());
    }
    return new Snapshot(current, tracking, timeouts, rollbacks,
        acquisition.snapshot(), usage.snapshot(), transactions.snapshot());
  }
}
