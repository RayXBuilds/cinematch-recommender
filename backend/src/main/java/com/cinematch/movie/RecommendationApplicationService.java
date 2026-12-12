package com.cinematch.movie;

import com.cinematch.auth.ProfileMapper;
import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.ModelPersonalizer;
import java.util.*;
import org.springframework.stereotype.Service;

/** Coordinates recommendation reads, model inference, ranking and observation writes. */
@Service
public class RecommendationApplicationService {
  private final CatalogCache catalog;
  private final LibraryMapper library;
  private final ProfileMapper profiles;
  private final NeighborService neighbors;
  private final FeedbackMapper feedback;
  private final ModelPersonalizer models;
  private final RecommendationService ranker;
  private final RecommendationObservation observations;
  private final RankingPolicy rankingPolicy;

  public RecommendationApplicationService(
      CatalogCache catalog,
      LibraryMapper library,
      ProfileMapper profiles,
      NeighborService neighbors,
      FeedbackMapper feedback,
      ModelPersonalizer models,
      RecommendationService ranker,
      RecommendationObservation observations,
      RankingPolicy rankingPolicy) {
    this.catalog = catalog;
    this.library = library;
    this.profiles = profiles;
    this.neighbors = neighbors;
    this.feedback = feedback;
    this.models = models;
    this.ranker = ranker;
    this.observations = observations;
    this.rankingPolicy = rankingPolicy;
  }

  public record Batch(
      List<RecommendationService.Pick> picks, String requestId, Status status) {}

  public record Genre(String name, int count) {}

  public record Status(List<Genre> tasteGenres, ModelPersonalizer.Context model) {}

  public Batch recommend(Long user, RecommendationService.Options options) {
    return recommend(user, options, false);
  }

  public Batch page(Long user, RecommendationService.Options options) {
    return recommend(user, options, true);
  }

  private Batch recommend(Long user, RecommendationService.Options options, boolean includeStatus) {
    var candidates =
        options.genres().isEmpty() && options.maxRuntime() == 0
            ? catalog.candidates()
            : catalog.candidates(options.genres(), options.maxRuntime());
    if (user == null) {
      var picks =
          ranker.rank(
              candidates, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(), options);
      var model =
          includeStatus
              ? models.status(candidates, List.of(), List.of())
              : ModelPersonalizer.Context.NONE;
      return new Batch(picks, null, new Status(List.of(), model));
    }

    var evidence = neighbors.load(user);
    var reviews = evidence.reviews();
    var history = library.preferenceMovies(user);
    var model = models.context(candidates, history, reviews);
    var preferences = profiles.preferences(user);
    var decision = rankingPolicy.decide(user, reviews.size(), preferences.tracking(), options, model,
        () -> ranker.headThreshold(candidates));
    var fusion = decision.fusion();
    var scores = new RecommendationService.Scores(
        evidence.scores(), fusion.predictions(), ModelPersonalizer.MODEL_WEIGHT, fusion.adjustments(),
        decision.boostTail());
    var preferredGenres =
        Arrays.stream(preferences.preferredGenres().split(","))
            .filter(g -> !g.isBlank())
            .toList();
    var picks =
        ranker.rankWithScores(
            candidates,
            history,
            library.entries(user),
            reviews,
            preferredGenres,
            new HashSet<>(feedback.hiddenIds(user)),
            options,
            scores);
    String requestId =
        observations.record(
            user, options.explore() ? "explore" : "balanced", reviews.size(), picks,
            decision.version(), decision.experiment());
    return new Batch(picks, requestId, new Status(tasteGenres(history, reviews), model));
  }

  public Status status(Long user) {
    List<LibraryMapper.Review> reviews = user == null ? List.of() : library.ratingSummaries(user);
    List<Movie> history = user == null ? List.of() : library.preferenceMovies(user);
    return new Status(
        tasteGenres(history, reviews), models.status(catalog.candidates(), history, reviews));
  }

  private List<Genre> tasteGenres(List<Movie> history, List<LibraryMapper.Review> reviews) {
    Set<Long> rated = new HashSet<>();
    reviews.forEach(r -> rated.add(r.movieId()));
    Map<String, Integer> genres = new TreeMap<>();
    for (var movie : history)
      if (rated.contains(movie.id()))
        for (String genre : movie.genres().split(","))
          if (!genre.isBlank()) genres.merge(genre.strip(), 1, Integer::sum);
    return genres.entrySet().stream().map(e -> new Genre(e.getKey(), e.getValue())).toList();
  }

  public List<Movie> starters(long user) {
    return models.starters(
        catalog.candidates(), library.ratingSummaries(user), new HashSet<>(feedback.hiddenIds(user)));
  }
}
