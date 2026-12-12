package com.cinematch.movie;

import com.cinematch.auth.AccountMapper;
import com.cinematch.catalog.MovieGenres;
import com.cinematch.recommender.ModelPersonalizer;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RecommendationController {
  private final AccountMapper accounts;
  private final RecommendationApplicationService recommendations;

  public RecommendationController(
      AccountMapper accounts, RecommendationApplicationService recommendations) {
    this.accounts = accounts;
    this.recommendations = recommendations;
  }

  private Long userId(Principal principal) {
    return principal == null ? null : accounts.findByUsername(principal.getName()).id();
  }

  public record Pick(
      Movie movie,
      String reason,
      boolean exploration,
      String requestId,
      String engine,
      String modelVersion,
      boolean modelApplied) {}

  public record Page(List<Pick> picks, Status status) {}

  public record Status(
      List<RecommendationApplicationService.Genre> tasteGenres,
      Map<String, Integer> model,
      String engine,
      String modelVersion,
      int mappedRatings,
      int mappedMovies,
      int minimumRatings,
      boolean ready,
      String message) {}

  @GetMapping("/api/recommendations/page")
  public Page page(
      Principal principal,
      @RequestParam(defaultValue = "balanced") String mode,
      @RequestParam(defaultValue = "") String genres,
      @RequestParam(defaultValue = "0") int maxRuntime,
      @RequestParam(defaultValue = "") String exclude) {
    var options = options(mode, genres, maxRuntime, exclude);
    Long user = userId(principal);
    var batch = recommendations.page(user, options);
    return new Page(picks(batch), describe(batch.status()));
  }

  @GetMapping("/api/recommendations")
  public List<Pick> recommendations(
      Principal principal,
      @RequestParam(defaultValue = "balanced") String mode,
      @RequestParam(defaultValue = "") String genres,
      @RequestParam(defaultValue = "0") int maxRuntime,
      @RequestParam(defaultValue = "") String exclude) {
    var options = options(mode, genres, maxRuntime, exclude);
    return picks(recommendations.recommend(userId(principal), options));
  }

  private RecommendationService.Options options(
      String mode, String genres, int maxRuntime, String exclude) {
    if (!Set.of("balanced", "explore").contains(mode)) throw bad("请选择有效的推荐模式");
    if (!Set.of(0, 90, 120, 180).contains(maxRuntime)) throw bad("请选择有效的观影时长");
    Set<String> selected = new LinkedHashSet<>();
    if (!genres.isBlank()) selected.addAll(Arrays.asList(genres.split(",", -1)));
    if (selected.size() > 3 || !MovieGenres.ALL.containsAll(selected))
      throw bad("最多选择三种有效电影类型");
    Set<Long> skipped = new HashSet<>();
    if (!exclude.isBlank()) {
      var parts = exclude.split(",", -1);
      if (parts.length > 120) throw bad("一次最多排除 120 部电影，请重新开始推荐");
      try {
        for (String part : parts) {
          long id = Long.parseLong(part);
          if (id <= 0) throw new NumberFormatException();
          skipped.add(id);
        }
      } catch (NumberFormatException e) {
        throw bad("电影编号格式不正确");
      }
    }
    return new RecommendationService.Options(mode.equals("explore"), selected, maxRuntime, skipped);
  }

  private List<Pick> picks(RecommendationApplicationService.Batch batch) {
    var current = batch.status().model();
    return batch.picks().stream()
        .map(
            p ->
                new Pick(
                    p.movie(),
                    p.reason(),
                    p.exploration(),
                    batch.requestId(),
                    current.engine(),
                    current.ready() ? current.modelVersion() : null,
                    current.scores().containsKey(p.movie().id())))
        .toList();
  }

  @GetMapping("/api/recommendations/status")
  public Status status(Principal principal) {
    return describe(recommendations.status(userId(principal)));
  }

  private Status describe(RecommendationApplicationService.Status status) {
    var context = status.model();
    return new Status(
        status.tasteGenres(),
        context.details(),
        context.engine(),
        context.modelVersion(),
        context.mappedRatings(),
        context.mappedMovies(),
        ModelPersonalizer.MINIMUM_RATINGS,
        context.ready(),
        context.ready()
            ? "协同模型已根据你的最新评分参与推荐"
            : context.modelVersion() == null
                ? "当前使用内容偏好与相似用户推荐"
                : "为至少 " + ModelPersonalizer.MINIMUM_RATINGS + " 部模型覆盖的电影评分，建立你的观影口味");
  }

  @GetMapping("/api/me/recommendations/starters")
  public List<Movie> starters(Principal principal) {
    return recommendations.starters(userId(principal));
  }

  private ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
