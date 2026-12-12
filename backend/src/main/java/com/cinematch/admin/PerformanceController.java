package com.cinematch.admin;

import com.cinematch.config.ApiPerformance;
import org.springframework.web.bind.annotation.*;

@RestController
public class PerformanceController {
  private final ApiPerformance performance;

  public PerformanceController(ApiPerformance performance) {
    this.performance = performance;
  }

  @GetMapping(ApiPerformance.REPORT_PATH)
  public ApiPerformance.Report report() {
    return performance.report();
  }
}
