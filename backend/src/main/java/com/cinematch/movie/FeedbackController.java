package com.cinematch.movie;

import com.cinematch.auth.AccountMapper;
import java.security.Principal;
import java.util.*;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/me/feedback")
public class FeedbackController {
  private final AccountMapper accounts;
  private final FeedbackMapper feedback;
  private final MovieMapper movies;
  private final RecommendationObservation observations;

  public FeedbackController(
      AccountMapper accounts,
      FeedbackMapper feedback,
      MovieMapper movies,
      RecommendationObservation observations) {
    this.accounts = accounts;
    this.feedback = feedback;
    this.movies = movies;
    this.observations = observations;
  }

  @GetMapping
  public List<Movie> get(Principal p) {
    return feedback.hiddenMovies(accounts.findByUsername(p.getName()).id());
  }

  @PutMapping("/{movieId}")
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Map<String, String> hide(
      Principal p, @PathVariable long movieId, @RequestParam(required = false) String requestId) {
    MovieController.require(movies, movieId);
    long user = accounts.findByUsername(p.getName()).id();
    // Take the observation lock before the feedback insert can acquire a foreign-key lock.
    observations.dismiss(user, requestId, movieId);
    feedback.hide(user, movieId);
    return Map.of("message", "将不再推荐这部电影，可在个人中心恢复");
  }

  @DeleteMapping("/{movieId}")
  public Map<String, String> restore(Principal p, @PathVariable long movieId) {
    feedback.restore(accounts.findByUsername(p.getName()).id(), movieId);
    return Map.of("message", "已恢复推荐");
  }
}
