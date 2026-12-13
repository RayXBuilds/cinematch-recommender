package com.cinematch.movie;

import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.ModelPersonalizer;
import java.util.*;
import org.springframework.stereotype.Service;

/** Coordinates recommendation reads, model inference, ranking and observation writes. */
@Service
public class RecommendationApplicationService {
  private final CatalogCache catalog;
  private final RecommendationReader reader;
  private final ModelPersonalizer models;
  private final RecommendationService ranker;
  private final RecommendationObservation observations;
  private final RankingPolicy rankingPolicy;
  private final ObservationWriteLimiter writes;

  public RecommendationApplicationService(
      CatalogCache catalog,
      RecommendationReader reader,
      ModelPersonalizer models,
      RecommendationService ranker,
      RecommendationObservation observations,
      RankingPolicy rankingPolicy,
      ObservationWriteLimiter writes) {
    this.catalog = catalog;
    this.reader = reader;
    this.models = models;
    this.ranker = ranker;
    this.observations = observations;
    this.rankingPolicy = rankingPolicy;
    this.writes = writes;
  }

  public record Batch(
      List<RecommendationService.Pick> picks, String requestId, Status status) {}

  public record Genre(String name, int count) {}

  public record Status(List<Genre> tasteGenres, ModelPersonalizer.Context model) {}

  public Batch recommend(String username, RecommendationService.Options options) {
    return recommend(username, options, false);
  }

  public Batch page(String username, RecommendationService.Options options) {
    return recommend(username, options, true);
  }

  private Batch recommend(String username, RecommendationService.Options options, boolean includeStatus) {
    var candidates =
        options.genres().isEmpty() && options.maxRuntime() == 0
            ? catalog.candidates()
            : catalog.candidates(options.genres(), options.maxRuntime());
    if (username == null) {
      var picks =
          ranker.rank(
              candidates, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(), options);
      var model =
          includeStatus
              ? models.status(candidates, List.of(), List.of())
              : ModelPersonalizer.Context.NONE;
      return new Batch(picks, null, new Status(List.of(), model));
    }

    var inputs = reader.forRanking(username);
    long user = inputs.userId();
    var reviews = inputs.evidence().reviews();
    var history = inputs.history();
    var model = models.context(candidates, history, reviews);
    var preferences = inputs.preferences();
    var decision = rankingPolicy.decide(user, reviews.size(), preferences.tracking(), options, model,
        () -> ranker.headThreshold(candidates));
    var fusion = decision.fusion();
    var scores = new RecommendationService.Scores(
        inputs.evidence().scores(), fusion.predictions(), ModelPersonalizer.MODEL_WEIGHT,
        fusion.adjustments(), decision.boostTail());
    var preferredGenres =
        Arrays.stream(preferences.preferredGenres().split(","))
            .filter(g -> !g.isBlank())
            .toList();
    var picks =
        ranker.rankWithScores(
            candidates,
            history,
            inputs.entries(),
            reviews,
            preferredGenres,
            inputs.hidden(),
            options,
            scores);
    // Empty pages and opted-out accounts need no write transaction. record() rechecks consent under lock.
    String requestId = !picks.isEmpty() && preferences.tracking()
        ? writes.call(username, () -> observations.record(
            user, options.explore() ? "explore" : "balanced", reviews.size(), picks,
            decision.version(), decision.experiment()))
        : null;
    return new Batch(
        picks, requestId, new Status(includeStatus ? tasteGenres(history, reviews) : List.of(), model));
  }

  public Status status(String username) {
    var history = username == null
        ? new RecommendationReader.History(List.of(), List.of()) : reader.forStatus(username);
    return new Status(
        tasteGenres(history.movies(), history.reviews()),
        models.status(catalog.candidates(), history.movies(), history.reviews()));
  }

  private List<Genre> tasteGenres(List<MovieProfile.Saved> history, List<LibraryMapper.Review> reviews) {
    Set<Long> rated = new HashSet<>();
    reviews.forEach(r -> rated.add(r.movieId()));
    Map<String, Integer> genres = new TreeMap<>();
    for (var movie : history)
      if (rated.contains(movie.id()))
        for (String genre : movie.genres().split(","))
          if (!genre.isBlank()) genres.merge(genre.strip(), 1, Integer::sum);
    return genres.entrySet().stream().map(e -> new Genre(e.getKey(), e.getValue())).toList();
  }

  public List<Movie> starters(String username) {
    return models.starters(catalog.candidates(), reader.starterExclusions(username));
  }
}
