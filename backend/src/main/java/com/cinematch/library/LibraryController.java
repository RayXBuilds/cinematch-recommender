package com.cinematch.library;

import com.cinematch.auth.CurrentAccount;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class LibraryController {
  private final LibraryService library;
  private final LibraryQueries queries;
  private final CurrentAccount currentAccount;

  public LibraryController(
      LibraryService library, LibraryQueries queries, CurrentAccount currentAccount) {
    this.queries = queries;
    this.library = library;
    this.currentAccount = currentAccount;
  }

  @GetMapping("/me/library")
  public LibraryService.Snapshot library(Principal user) {
    return library.snapshot(currentAccount.id(user));
  }

  @PutMapping("/me/library/{movieId}")
  public Map<String, String> save(
      Principal user, @PathVariable long movieId, @Valid @RequestBody Status input) {
    library.save(currentAccount.id(user), movieId, input.status());
    return Map.of("message", "片单已更新");
  }

  @DeleteMapping("/me/library/{movieId}")
  public Map<String, String> remove(Principal user, @PathVariable long movieId) {
    library.remove(currentAccount.id(user), movieId);
    return Map.of("message", "已从片单移除");
  }

  @PutMapping("/me/library/batch")
  public Map<String, String> batch(Principal user, @Valid @RequestBody Batch input) {
    int count = library.batch(currentAccount.id(user), input.movieIds(), input.action());
    return Map.of("message", "已更新 " + count + " 部电影");
  }

  public record RestoreEntry(
      @Positive long movieId, @Pattern(regexp = "WATCHLIST|WATCHED") String status) {}

  public record Restore(
      @NotEmpty @Size(max = 100) List<@NotNull @Valid RestoreEntry> entries,
      @Pattern(regexp = "WATCHLIST|WATCHED|REMOVE") String expectedStatus) {}

  @PutMapping("/me/library/restore")
  public Map<String, String> restore(Principal user, @Valid @RequestBody Restore input) {
    library.restore(
        user.getName(),
        input.entries().stream().map(e -> new LibraryMapper.Entry(e.movieId(), e.status())).toList(),
        input.expectedStatus());
    return Map.of("message", "片单已恢复");
  }

  @DeleteMapping("/me/reviews/{movieId}")
  public Map<String, String> deleteReview(
      Principal user, @PathVariable long movieId,
      @RequestHeader(value = "X-Review-Version", required = false) String version) {
    library.deleteReview(user.getName(), movieId, version);
    return Map.of("message", "评分和短评已删除，看过状态保留");
  }

  public record Batch(
      @NotEmpty @Size(max = 100) List<@NotNull @Positive Long> movieIds,
      @NotNull @Pattern(regexp = "WATCHLIST|WATCHED|REMOVE") String action) {}

  @PutMapping("/me/reviews/{movieId}")
  public Map<String, String> review(
      Principal user, @PathVariable long movieId, @Valid @RequestBody Rating input,
      @RequestHeader(value = "X-Review-Version", required = false) String version) {
    String saved = library.review(user.getName(), movieId, input.stars(), input.body(), version);
    return Map.of("message", "已记录你的观影感受", "version", saved);
  }

  @GetMapping("/movies/{movieId}/reviews")
  public List<LibraryQueries.PublicReview> reviews(@PathVariable long movieId) {
    return queries.publicReviews(movieId);
  }

  public record Status(@NotNull @Pattern(regexp = "WATCHLIST|WATCHED") String status) {}

  public record Rating(@Min(1) @Max(5) int stars, @NotNull @Size(max = 2000) String body) {}
}
