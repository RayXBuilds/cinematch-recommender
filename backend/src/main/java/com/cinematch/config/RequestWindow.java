package com.cinematch.config;

import com.cinematch.config.ApiPerformance.*;

/** Per route, under the histogram lock. The current 10-second bucket and its 29 predecessors. */
final class RequestWindow {
  static final int BUCKET_SECONDS = 10;
  static final int SECONDS = 300;
  private final Bucket[] buckets = new Bucket[SECONDS / BUCKET_SECONDS];

  private static final class Bucket {
    long tick, requests, serverErrors, slowRequests;
  }

  private static long tick(long nanos) {
    return Math.floorDiv(nanos, BUCKET_SECONDS * 1_000_000_000L);
  }

  void add(long nanos, boolean serverError, boolean slow) {
    long now = tick(nanos);
    int index = Math.floorMod(now, buckets.length);
    var bucket = buckets[index];
    if (bucket == null || bucket.tick != now) {
      bucket = buckets[index] = new Bucket();
      bucket.tick = now;
    }
    bucket.requests++;
    if (serverError) bucket.serverErrors++;
    if (slow) bucket.slowRequests++;
  }

  Signal snapshot(long nanos, String method, String path, Thresholds limits) {
    long now = tick(nanos);
    long count = 0, errors = 0, slow = 0;
    for (var bucket : buckets) {
      if (bucket == null || now - bucket.tick >= buckets.length) continue;
      count += bucket.requests;
      errors += bucket.serverErrors;
      slow += bucket.slowRequests;
    }
    State state = State.LOW_SAMPLE;
    if (count >= limits.minRequests()) {
      boolean highErrors = errors * 100 >= count * limits.errorPercent();
      boolean highLatency = slow * 100 >= count * limits.slowPercent();
      if (highErrors) state = highLatency ? State.ERRORS_AND_SLOW : State.ERRORS;
      else state = highLatency ? State.SLOW : State.OK;
    }
    return new Signal(method, path, count, errors, slow, state);
  }
}
