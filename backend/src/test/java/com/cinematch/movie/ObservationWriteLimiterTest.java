package com.cinematch.movie;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

class ObservationWriteLimiterTest {
  private final ObservationWriteLimiter limiter = new ObservationWriteLimiter();

  @Test
  void twoWritersMayEnterAndAnotherAccountDoesNotShareTheirQueue() throws Exception {
    var entered = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    Runnable hold = () -> limiter.run("same", () -> {
      entered.countDown();
      try {
        assertTrue(release.await(5, SECONDS));
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(hold);
      var second = pool.submit(hold);
      try {
        assertTrue(entered.await(3, SECONDS));
        assertEquals(1, limiter.activeAccounts());
        assertEquals(2, limiter.call("other", limiter::activeAccounts));
        // Both slots remain occupied. After a bounded wait the DB still gets the write.
        long start = System.nanoTime();
        assertEquals("recorded", limiter.call("same", () -> "recorded"));
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(90));
        var metrics = limiter.snapshot();
        assertEquals(3, metrics.immediate());
        assertEquals(1, metrics.waits().count());
        assertTrue(metrics.waits().avgMs() >= 90);
        assertEquals(1, metrics.timeouts());
        assertEquals(0, metrics.waiting());
        assertFalse(metrics.toString().contains("same"));
        assertEquals(1, limiter.activeAccounts());
      } finally {
        release.countDown();
      }
      first.get(3, SECONDS);
      second.get(3, SECONDS);
    }
    assertEquals(0, limiter.activeAccounts());
  }

  @Test
  void interruptedWaitDoesNotWriteOrLeaveAnAccountBehind() {
    var written = new AtomicBoolean();
    Thread.currentThread().interrupt();
    try {
      var error = assertThrows(ResponseStatusException.class,
          () -> limiter.run("viewer", () -> written.set(true)));
      assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertFalse(written.get());
    assertEquals(1, limiter.snapshot().interruptions());
    assertEquals(0, limiter.snapshot().waits().count());
    assertEquals(0, limiter.snapshot().waiting());
    assertEquals(0, limiter.activeAccounts());
  }

  @Test
  void failuresReleaseTheSlotAndExistingTransactionsBypassTheQueue() {
    var failure = new IllegalArgumentException();
    assertSame(failure, assertThrows(IllegalArgumentException.class,
        () -> limiter.run("viewer", () -> { throw failure; })));
    assertEquals(0, limiter.activeAccounts());
    var before = limiter.snapshot();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertEquals(0, limiter.call("viewer", limiter::activeAccounts));
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    assertEquals(before, limiter.snapshot());
    assertEquals(1, limiter.call("viewer", limiter::activeAccounts));
    assertEquals(0, limiter.activeAccounts());
  }
}
