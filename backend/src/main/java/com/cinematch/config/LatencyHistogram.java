package com.cinematch.config;

/** Fixed memory. Owners synchronize updates and snapshots with their other counters. */
public final class LatencyHistogram {
  private static final long[] LIMITS_MICROS = {
    0, 10, 25, 50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000,
    200_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 10_000_000, 30_000_000, 60_000_000
  };
  private final long[] buckets = new long[LIMITS_MICROS.length];
  private long count, maxNanos;
  private double totalNanos;

  public void add(long nanos) {
    count++;
    totalNanos += nanos;
    maxNanos = Math.max(nanos, maxNanos);
    for (int i = 0; i < buckets.length; i++) {
      if (nanos <= LIMITS_MICROS[i] * 1000) {
        buckets[i]++;
        break;
      }
    }
  }

  public record Timing(long count, double avgMs, double p95Ms, double maxMs) {}

  public Timing snapshot() {
    // Nearest rank ceil(0.95 * n). An overflow bucket uses the observed maximum.
    long rank = count - count / 20;
    long bound = maxNanos;
    for (int i = 0; i < buckets.length; i++) {
      rank -= buckets[i];
      if (rank <= 0) {
        bound = Math.min(bound, LIMITS_MICROS[i] * 1000);
        break;
      }
    }
    return new Timing(count, Math.round(totalNanos / Math.max(1, count) / 1000) / 1000.0,
        Math.ceil(bound / 1000.0) / 1000.0, Math.ceil(maxNanos / 1000.0) / 1000.0);
  }
}
