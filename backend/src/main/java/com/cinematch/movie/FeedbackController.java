package com.cinematch.movie;

import com.cinematch.auth.CurrentAccount;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/me/feedback")
public class FeedbackController {
  private final CurrentAccount currentAccount;
  private final FeedbackMapper feedback;
  private final FeedbackService service;
  private final ObservationWriteLimiter writes;

  public FeedbackController(
      CurrentAccount currentAccount,
      FeedbackMapper feedback,
      FeedbackService service,
      ObservationWriteLimiter writes) {
    this.currentAccount = currentAccount;
    this.feedback = feedback;
    this.service = service;
    this.writes = writes;
  }

  @GetMapping
  public List<Movie> get(Principal p) {
    return feedback.hiddenMovies(currentAccount.id(p));
  }

  @GetMapping("/page")
  public FeedbackService.Page page(
      Principal p, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "5") int size) {
    if (page < 1 || page > 10000 || size < 1 || size > 48)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数无效");
    return service.page(p.getName(), page, size);
  }

  @PutMapping("/{movieId}")
  public Map<String, String> hide(
      Principal p, @PathVariable long movieId, @RequestParam(required = false) String requestId) {
    String username = p.getName();
    if (requestId == null || requestId.length() != 36) service.hide(username, movieId, null);
    else writes.run(username, () -> service.hide(username, movieId, requestId));
    return Map.of("message", "将不再推荐这部电影，可在个人中心恢复");
  }

  @DeleteMapping("/{movieId}")
  public Map<String, String> restore(Principal p, @PathVariable long movieId) {
    feedback.restore(currentAccount.id(p), movieId);
    return Map.of("message", "已恢复推荐");
  }
}
