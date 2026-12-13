package com.cinematch.admin;

import com.cinematch.config.ApiPerformance;
import com.cinematch.config.DatabasePerformance;
import com.cinematch.movie.ObservationWriteLimiter;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
public class PerformanceController {
  private final ApiPerformance performance;
  private final DatabasePerformance database;
  private final ObservationWriteLimiter writes;

  public PerformanceController(
      ApiPerformance performance, DatabasePerformance database, ObservationWriteLimiter writes) {
    this.performance = performance;
    this.database = database;
    this.writes = writes;
  }

  public record Report(
      Instant startedAt, List<ApiPerformance.Row> routes, ApiPerformance.Recent recent,
      DatabasePerformance.Snapshot database, ObservationWriteLimiter.Snapshot observationWrites) {}

  @GetMapping(ApiPerformance.REPORT_PATH)
  public Report report() {
    var api = performance.report();
    return new Report(api.startedAt(), api.routes(), api.recent(), database.snapshot(), writes.snapshot());
  }
}
