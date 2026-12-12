package com.cinematch.movie;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class CatalogReadsTest {
  @Test
  void coalescesConcurrentReadersWithoutBlockingOtherFilters() throws Exception {
    var cache = new CatalogReads<String, Integer>(4, 100, () -> 0);
    var calls = new AtomicInteger();
    var waiting = new CountDownLatch(8);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(9)) {
      var results = new ArrayList<Future<Integer>>();
      for (int i = 0; i < 8; i++) {
        results.add(pool.submit(() -> {
          waiting.countDown();
          return cache.get("popular", () -> {
            await(release);
            return calls.incrementAndGet();
          });
        }));
      }
      try {
        assertTrue(waiting.await(5, SECONDS));
        assertEquals(42, pool.submit(() -> cache.get("recent", () -> 42)).get(5, SECONDS));
      } finally {
        release.countDown();
      }
      for (var result : results) assertEquals(1, result.get(5, SECONDS));
      assertEquals(1, calls.get());
    }
  }

  @Test
  void invalidationDoesNotWaitForOldQueriesOrAllowThemToRefillTheCache() throws Exception {
    var cache = new CatalogReads<String, Integer>(1, 100, () -> 0);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var old = pool.submit(() -> cache.get("page", () -> {
        started.countDown();
        await(release);
        return 1;
      }));
      try {
        assertTrue(started.await(5, SECONDS));
        var fresh = pool.submit(() -> {
          cache.clear();
          return cache.get("page", () -> 2);
        });
        assertEquals(2, fresh.get(5, SECONDS));
      } finally {
        release.countDown();
      }
      assertEquals(1, old.get(5, SECONDS));
      assertEquals(2, cache.get("page", () -> 3));
    }
  }

  @Test
  void entriesExpireAtTtlAndFailuresAreNeverCached() {
    var clock = new AtomicLong(0);
    var cache = new CatalogReads<Integer, Integer>(2, 10, clock::get);
    var failure = new IllegalStateException("temporary");
    assertSame(failure, assertThrows(IllegalStateException.class,
        () -> cache.get(1, () -> { throw failure; })));
    assertEquals(1, cache.get(1, () -> 1));
    assertEquals(2, cache.get(2, () -> 2));
    clock.set(9);
    assertEquals(1, cache.get(1, () -> 3));
    assertEquals(4, cache.get(3, () -> 4));
    assertEquals(5, cache.get(2, () -> 5)); // key 2 was the least recently used
    clock.set(18);
    assertEquals(4, cache.get(3, () -> 6));
    clock.set(19);
    assertEquals(6, cache.get(3, () -> 6));
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
