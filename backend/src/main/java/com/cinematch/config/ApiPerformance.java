package com.cinematch.config;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.*;
import org.springframework.web.servlet.config.annotation.*;

/** Process-local MVC timings. Never use request URIs, parameters or identities as labels. */
@Component
public final class ApiPerformance implements WebMvcConfigurer, HandlerInterceptor {
  public static final String REPORT_PATH = "/api/admin/performance";
  private static final Logger log = LoggerFactory.getLogger(ApiPerformance.class);
  private static final String START = ApiPerformance.class.getName() + ".start";
  private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
  private static final int MAX_ROUTES = 256;

  private final Instant startedAt = Instant.now();
  private final Map<Route, Histogram> routes = new ConcurrentHashMap<>();
  private final LongSupplier clock;
  private final Thresholds thresholds;

  @Autowired
  public ApiPerformance(
      @Value("${app.performance.min-requests:20}") int minRequests,
      @Value("${app.performance.error-percent:5}") int errorPercent,
      @Value("${app.performance.slow-ms:1000}") int slowMs,
      @Value("${app.performance.slow-percent:10}") int slowPercent) {
    this(System::nanoTime, new Thresholds(minRequests, errorPercent, slowMs, slowPercent));
  }

  ApiPerformance(LongSupplier clock, Thresholds thresholds) {
    this.clock = clock;
    this.thresholds = thresholds;
  }

  private record Route(String method, String path) {}

  private record Start(Route route, long nanos) {}

  public record Row(
      String method, String path, long requests, long failures, double avgMs, double p95Ms, double maxMs) {}

  public record Thresholds(int minRequests, int errorPercent, int slowMs, int slowPercent) {
    public Thresholds {
      if (minRequests < 1 || slowMs < 1 || errorPercent < 1 || errorPercent > 100
          || slowPercent < 1 || slowPercent > 100)
        throw new IllegalArgumentException("接口告警样本量和耗时须为正整数，百分比须在 1–100 之间");
    }
  }

  public enum State {
    LOW_SAMPLE, OK, ERRORS, SLOW, ERRORS_AND_SLOW;

    boolean alerting() {
      return this != LOW_SAMPLE && this != OK;
    }
  }

  public record Signal(
      String method, String path, long requests, long serverErrors, long slowRequests, State state) {}

  public record Recent(int seconds, Thresholds thresholds, List<Signal> routes) {}

  public record Report(Instant startedAt, List<Row> routes, Recent recent) {}

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(this).addPathPatterns("/api/**").excludePathPatterns(REPORT_PATH);
  }

  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (request.getDispatcherType() == DispatcherType.REQUEST
        && handler instanceof HandlerMethod
        && METHODS.contains(request.getMethod())
        && request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String path
        && path.startsWith("/api/")) {
      request.setAttribute(START, new Start(new Route(request.getMethod(), path), clock.getAsLong()));
    }
    return true;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable Exception ex) {
    if (!(request.getAttribute(START) instanceof Start start)) return;
    request.removeAttribute(START);
    long elapsed = clock.getAsLong() - start.nanos();
    record(start.route(), elapsed, response.getStatus(), ex != null);
  }

  private void record(Route route, long elapsed, int status, boolean exception) {
    var histogram = routes.get(route);
    if (histogram == null) {
      // Only the first completed request for each route needs the registry lock.
      synchronized (routes) {
        if (routes.size() >= MAX_ROUTES && !routes.containsKey(route)) return;
        histogram = routes.computeIfAbsent(route, key -> new Histogram());
      }
    }
    histogram.add(elapsed, exception || status >= 400, exception || status >= 500);
  }

  public Report report() {
    var recent = routes.entrySet().stream()
        .map(e -> e.getValue().recent(e.getKey()))
        .filter(r -> r.requests() > 0)
        .sorted(Comparator.comparing(Signal::path).thenComparing(Signal::method))
        .toList();
    var rows =
        routes.entrySet().stream()
            .map(e -> e.getValue().snapshot(e.getKey()))
            .filter(r -> r.requests() > 0)
            .sorted(
                Comparator.comparingDouble(Row::p95Ms)
                    .reversed()
                    .thenComparing(Comparator.comparingLong(Row::requests).reversed())
                    .thenComparing(Row::path)
                    .thenComparing(Row::method))
            .toList();
    return new Report(startedAt, rows, new Recent(RequestWindow.SECONDS, thresholds, recent));
  }

  // Emit transitions even when nobody is viewing the dashboard. A quiet route can lose its
  // sample without demonstrating recovery, so distinguish LOW_SAMPLE from OK.
  @Scheduled(fixedDelay = RequestWindow.BUCKET_SECONDS * 1000)
  void checkAlerts() {
    routes.forEach((route, histogram) -> {
      var signal = histogram.recent(route);
      State previous = histogram.lastCheck;
      histogram.lastCheck = signal.state();
      if (previous == signal.state() || !(previous.alerting() || signal.state().alerting())) return;
      var entry = signal.state().alerting() ? log.atWarn() : log.atInfo();
      entry.log("API alert {} {} {} -> {} requests={} serverErrors={} slowRequests={}",
          route.method(), route.path(), previous, signal.state(), signal.requests(),
          signal.serverErrors(), signal.slowRequests());
    });
  }

  private final class Histogram {
    private static final long[] LIMITS =
        {1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 30000, 60000};
    private final long[] counts = new long[LIMITS.length];
    private final RequestWindow window = new RequestWindow();
    private State lastCheck = State.LOW_SAMPLE; // Accessed only by the fixed-delay scheduler.
    private long requests, failures, maxNanos;
    private double totalNanos;

    synchronized void add(long nanos, boolean failed, boolean serverError) {
      window.add(clock.getAsLong(), serverError, nanos >= thresholds.slowMs() * 1_000_000L);
      requests++;
      if (failed) failures++;
      totalNanos += nanos;
      maxNanos = Math.max(nanos, maxNanos);
      for (int i = 0; i < LIMITS.length; i++) {
        if (nanos <= LIMITS[i] * 1_000_000L) {
          counts[i]++;
          break;
        }
      }
    }

    synchronized Signal recent(Route route) {
      return window.snapshot(clock.getAsLong(), route.method(), route.path(), thresholds);
    }

    synchronized Row snapshot(Route route) {
      // Nearest rank ceil(0.95 * n). An overflow bucket uses the observed maximum.
      long rank = requests - requests / 20;
      long bound = maxNanos;
      for (int i = 0; i < counts.length; i++) {
        rank -= counts[i];
        if (rank <= 0) {
          bound = Math.min(bound, LIMITS[i] * 1_000_000L);
          break;
        }
      }
      return new Row(
          route.method(),
          route.path(),
          requests,
          failures,
          Math.round(totalNanos / Math.max(1, requests) / 1000) / 1000.0,
          Math.ceil(bound / 1000.0) / 1000.0,
          Math.ceil(maxNanos / 1000.0) / 1000.0);
    }
  }
}
