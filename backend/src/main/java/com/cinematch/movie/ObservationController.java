package com.cinematch.movie;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ObservationController {
  private final RecommendationObservation observations;
  private final ObservationWriteLimiter writes;

  public ObservationController(
      RecommendationObservation observations, ObservationWriteLimiter writes) {
    this.observations = observations;
    this.writes = writes;
  }

  public record Event(
      @NotBlank @Size(max = 36) String requestId,
      @Positive long movieId,
      @NotNull @Pattern(regexp = "exposure|click") String event) {}

  public record Setting(@NotNull Boolean enabled) {}

  public record Exposures(
      @NotBlank @Size(max = 36) String requestId,
      @NotEmpty @Size(max = 12) List<@NotNull @Positive Long> movieIds) {}

  @PostMapping("/api/me/recommendation-events")
  public Map<String, String> event(Principal p, @Valid @RequestBody Event in) {
    String username = p.getName();
    writes.run(username, () -> observations.event(username, in.requestId(), in.movieId(), in.event()));
    return Map.of("message", "已记录");
  }

  @PostMapping("/api/me/recommendation-exposures")
  public Map<String, String> exposures(Principal p, @Valid @RequestBody Exposures in) {
    String username = p.getName();
    writes.run(username, () -> observations.expose(username, in.requestId(), in.movieIds()));
    return Map.of("message", "已记录");
  }

  @GetMapping("/api/me/recommendation-settings")
  public Setting settings(Principal p) {
    return new Setting(observations.enabled(p.getName()));
  }

  @PutMapping("/api/me/recommendation-settings")
  public Setting settings(Principal p, @Valid @RequestBody Setting in) {
    observations.setting(p.getName(), in.enabled());
    return in;
  }

  @DeleteMapping("/api/me/recommendation-history")
  public Map<String, String> clear(Principal p) {
    observations.clear(p.getName());
    return Map.of("message", "推荐观察记录已清除，片单和评分保留");
  }

  @GetMapping("/api/admin/recommendation-metrics")
  public Map<String, Object> metrics(@RequestParam(defaultValue = "30") int days) {
    if (!Set.of(7, 30, 90).contains(days))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择 7、30 或 90 天");
    return Map.of(
        "days",
        days,
        "algorithmVersion",
        RecommendationObservation.VERSION,
        "groups",
        observations.metrics(days),
        "attributionDays",
        7,
        "retainedRequestsPerUser",
        ObservationRetention.LIMIT);
  }
}
