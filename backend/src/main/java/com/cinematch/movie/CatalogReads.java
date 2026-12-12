package com.cinematch.movie;

import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.function.*;

/** Bounded process-local reads. Concurrent callers for one key await the same database result. */
final class CatalogReads<K, V> {
  private record Entry<V>(long created, FutureTask<V> task) {}

  private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, .75f, true);
  private final int capacity;
  private final long ttl;
  private final LongSupplier clock;

  CatalogReads(int capacity, long ttl, LongSupplier clock) {
    this.capacity = capacity;
    this.ttl = ttl;
    this.clock = clock;
  }

  V get(K key, Supplier<V> loader) {
    Entry<V> entry;
    synchronized (entries) {
      long now = clock.getAsLong();
      entry = entries.get(key);
      if (entry == null || now - entry.created() >= ttl) {
        entry = new Entry<>(now, new FutureTask<>(loader::get));
        entries.put(key, entry);
        if (entries.size() > capacity) entries.pollFirstEntry();
      }
    }
    // FutureTask runs once, on the requesting thread. Never do JDBC work under the map lock.
    entry.task().run();
    try {
      return entry.task().get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("读取片库时被中断", e);
    } catch (ExecutionException e) {
      synchronized (entries) {
        entries.remove(key, entry);
      }
      if (e.getCause() instanceof RuntimeException failure) throw failure;
      if (e.getCause() instanceof Error failure) throw failure;
      throw new IllegalStateException(e.getCause());
    }
  }

  void clear() {
    synchronized (entries) {
      // An older in-flight call may finish for its original caller, but cannot refill this map.
      entries.clear();
    }
  }
}
