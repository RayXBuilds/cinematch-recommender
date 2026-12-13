package com.cinematch.movie;

import com.cinematch.config.LatencyHistogram;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Keep bursts from one viewer from occupying the whole pool waiting for the same row lock. */
@Component
public final class ObservationWriteLimiter {
  private static final int PER_ACCOUNT = 2;
  private static final int WAIT_MS = 100;

  public record Snapshot(
      int perAccount, int limitMs, int waiting, long immediate, long timeouts,
      long interruptions, LatencyHistogram.Timing waits) {}

  private final LongAdder immediate = new LongAdder();
  private final LatencyHistogram waits = new LatencyHistogram();
  private int waiting;
  private long timeouts, interruptions;

  public synchronized Snapshot snapshot() {
    return new Snapshot(PER_ACCOUNT, WAIT_MS, waiting, immediate.sum(), timeouts,
        interruptions, waits.snapshot());
  }

  private static final class Slots {
    // One transaction can start while its predecessor is committing.
    final Semaphore permits = new Semaphore(PER_ACCOUNT, true);
    int references; // Holders and waiters. Changed only by compute on this username.
  }

  private final ConcurrentHashMap<String, Slots> active = new ConcurrentHashMap<>();

  void run(String username, Runnable write) {
    call(username, () -> {
      write.run();
      return null;
    });
  }

  <T> T call(String username, Supplier<T> write) {
    // Never wait here while holding a connection. The database lock remains authoritative.
    if (TransactionSynchronizationManager.isActualTransactionActive()) return write.get();
    var slots = active.compute(username, (key, existing) -> {
      var current = existing == null ? new Slots() : existing;
      current.references++;
      return current;
    });
    boolean acquired = false;
    try {
      // Unlike tryAcquire(), the zero-timeout overload respects the fair queue.
      acquired = slots.permits.tryAcquire(0, TimeUnit.NANOSECONDS);
      if (acquired) immediate.increment();
      else acquired = awaitSlot(slots.permits);
      return write.get();
    } catch (InterruptedException interrupted) {
      synchronized (this) {
        interruptions++;
      }
      Thread.currentThread().interrupt();
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "观察写入等待中断", interrupted);
    } finally {
      if (acquired) slots.permits.release();
      active.compute(username, (key, current) -> --current.references == 0 ? null : current);
    }
  }

  private boolean awaitSlot(Semaphore permits) throws InterruptedException {
    synchronized (this) {
      waiting++;
    }
    long start = System.nanoTime();
    try {
      boolean acquired = permits.tryAcquire(WAIT_MS, TimeUnit.MILLISECONDS);
      long elapsed = System.nanoTime() - start;
      synchronized (this) {
        waits.add(elapsed);
        if (!acquired) timeouts++; // Fall through to the usual database lock.
      }
      return acquired;
    } finally {
      synchronized (this) {
        waiting--;
      }
    }
  }

  int activeAccounts() {
    return active.size();
  }
}
