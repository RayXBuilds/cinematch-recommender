package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class ApiPerformanceTest {
  private final AtomicLong clock = new AtomicLong();
  private final ApiPerformance metrics =
      new ApiPerformance(clock::get, new ApiPerformance.Thresholds(20, 5, 1000, 10));
  private final HandlerMethod handler;

  ApiPerformanceTest() throws NoSuchMethodException {
    handler = new HandlerMethod(metrics, "report");
  }

  private void request(String method, String path, long nanos, int status, Exception ex) {
    var request = new MockHttpServletRequest(method, "/api/movies/123");
    if (path != null) request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, path);
    var response = new MockHttpServletResponse();
    assertTrue(metrics.preHandle(request, response, handler));
    clock.addAndGet(nanos);
    response.setStatus(status);
    metrics.afterCompletion(request, response, handler, ex);
    assertEquals(status, response.getStatus());
  }

  @Test
  void roundedUpperBoundsIncludeExactBucketLimitsAndOutliers() {
    String path = "/api/movies/{id}";
    for (int i = 0; i < 18; i++) request("GET", path, 1_000_000, 200, null);
    request("GET", path, 2_000_000, 503, null);
    request("GET", path, 80_000_000, 200, new RuntimeException());
    request("PUT", path, 60_000_000_001L, 400, null);
    request("POST", "/api/small", 1_003_001, 201, null);
    var rows = metrics.report().routes();
    assertEquals(3, rows.size());
    assertEquals(60000.001, rows.getFirst().p95Ms());
    assertEquals(60000.001, rows.getFirst().maxMs());
    assertEquals(1, rows.getFirst().failures());
    assertEquals(new ApiPerformance.Row("GET", path, 20, 2, 5, 2, 80), rows.get(1));
    assertEquals(1.004, rows.getLast().p95Ms());
    assertEquals(1.003, rows.getLast().avgMs());
  }

  @Test
  void unknownMethodsAndMissingTemplatesNeverUseRequestDataAsLabels() {
    request("POST", null, 100, 404, null);
    request("GET", "/movie/{id}", 100, 200, null);
    request("CUSTOM", "/api/movies/{id}", 100, 200, null);
    assertTrue(metrics.report().routes().isEmpty());
    assertTrue(metrics.report().recent().routes().isEmpty());
  }

  @Test
  void thresholdsUseCompletedRequestsPerMethodAndDoNotCountClientErrors() {
    String path = "/api/movies/{id}";
    request("GET", path, 1_000_000_000L, 503, null);
    request("GET", path, 1_000_000_000L, 200, null);
    for (int i = 0; i < 17; i++) request("GET", path, 999, 403, null);
    request("POST", path, 10, 200, new RuntimeException("private"));
    var recent = metrics.report().recent();
    assertEquals(300, recent.seconds());
    assertEquals(new ApiPerformance.Signal("GET", path, 19, 1, 2, ApiPerformance.State.LOW_SAMPLE),
        recent.routes().getFirst());
    assertEquals(1, recent.routes().getLast().serverErrors());
    request("GET", path, 999_999_999L, 200, null);
    assertEquals(ApiPerformance.State.ERRORS_AND_SLOW,
        metrics.report().recent().routes().getFirst().state());
    request("GET", path, 1_000_000_000L, 200, null);
    assertEquals(ApiPerformance.State.SLOW, metrics.report().recent().routes().getFirst().state());
    assertEquals(18, metrics.report().routes().getFirst().failures());
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void schedulerLogsChangesOnlyAndDoesNotTreatSilenceAsRecovery(CapturedOutput output) {
    String path = "/api/movies/{id}";
    for (int i = 0; i < 20; i++) request("GET", path, 0, i == 0 ? 500 : 200, null);
    metrics.checkAlerts();
    metrics.report();
    metrics.checkAlerts();
    request("GET", path, 0, 200, null);
    metrics.checkAlerts();
    clock.set(10_000_000_000L);
    request("GET", path, 0, 500, null);
    metrics.checkAlerts();
    clock.set(300_000_000_000L);
    metrics.checkAlerts();
    metrics.checkAlerts();
    var logs = output.getAll().lines().filter(line -> line.contains("API alert GET " + path)).toList();
    assertEquals(4, logs.size());
    assertTrue(logs.get(0).contains("LOW_SAMPLE -> ERRORS"));
    assertTrue(logs.get(1).contains("ERRORS -> OK"));
    assertTrue(logs.get(2).contains("OK -> ERRORS"));
    assertTrue(logs.get(3).contains("ERRORS -> LOW_SAMPLE"));
    assertEquals(1, metrics.report().recent().routes().getFirst().requests());
    request("GET", path, 0, 200, null);
    assertEquals(2, metrics.report().recent().routes().getFirst().requests());
    clock.set(600_000_000_000L);
    assertTrue(metrics.report().recent().routes().isEmpty());
    assertEquals(23, metrics.report().routes().getFirst().requests());
  }

  @Test
  void invalidThresholdsFailAtStartup() {
    assertThrows(IllegalArgumentException.class, () -> new ApiPerformance(0, 5, 1000, 10));
    assertThrows(IllegalArgumentException.class, () -> new ApiPerformance(20, 0, 1000, 10));
    assertThrows(IllegalArgumentException.class, () -> new ApiPerformance(20, 5, -1, 10));
    assertThrows(IllegalArgumentException.class, () -> new ApiPerformance(20, 5, 1000, 101));
  }

  @Test
  void concurrentFirstRequestsPreserveCountsAndCapacity() {
    IntStream.range(0, 1000)
        .parallel()
        .forEach(i -> request("GET", "/api/sample", 0, i % 2 == 0 ? 200 : 500, null));
    IntStream.range(0, 500)
        .parallel()
        .forEach(i -> request("GET", "/api/template" + i, 0, 200, null));
    request("GET", "/api/sample", 0, 200, null);
    var rows = metrics.report().routes();
    assertEquals(256, rows.size());
    assertEquals(1001, rows.getFirst().requests());
    assertEquals(500, rows.getFirst().failures());
    var signals = metrics.report().recent().routes();
    assertEquals(256, signals.size());
    var first = signals.stream().filter(s -> s.path().equals("/api/sample")).findFirst().orElseThrow();
    assertEquals(1001, first.requests());
    assertEquals(500, first.serverErrors());
  }
}
