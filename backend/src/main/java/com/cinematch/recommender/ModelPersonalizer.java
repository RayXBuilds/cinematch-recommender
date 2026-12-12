package com.cinematch.recommender;

import com.cinematch.library.LibraryMapper;
import com.cinematch.movie.Movie;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class ModelPersonalizer {
  public static final int MINIMUM_RATINGS = 3;
  public static final double MODEL_WEIGHT = .45;

  public record Context(
      String modelVersion,
      int mappedRatings,
      int mappedMovies,
      Map<String, Integer> details,
      Map<Long, Double> scores,
      Map<Long, Integer> trainingCounts) {
    public static final Context NONE = new Context(null, 0, 0, Map.of(), Map.of(), Map.of());

    public boolean ready() {
      // Readiness depends on verified mappings, even when only status was requested.
      return modelVersion != null && mappedRatings >= MINIMUM_RATINGS;
    }

    public String engine() {
      return ready() ? "als-hybrid" : "hybrid";
    }

    public String version() {
      return ready() ? "als-v1:" + modelVersion : "hybrid-v2.1";
    }
  }

  private final ModelRegistry registry;
  private final boolean sparseRanking;

  public ModelPersonalizer(ModelRegistry registry) {
    this(registry, true);
  }

  @Autowired
  public ModelPersonalizer(
      ModelRegistry registry, @Value("${app.recommender.sparse-ranking:true}") boolean sparseRanking) {
    this.registry = registry;
    this.sparseRanking = sparseRanking;
  }

  public Context status(
      List<Movie> candidates, List<Movie> history, List<LibraryMapper.Review> reviews) {
    return prepare(candidates, history, reviews, false);
  }

  public Context context(
      List<Movie> candidates, List<Movie> history, List<LibraryMapper.Review> reviews) {
    return prepare(candidates, history, reviews, true);
  }

  private Context prepare(
      List<Movie> candidates,
      List<Movie> history,
      List<LibraryMapper.Review> reviews,
      boolean scoreCandidates) {
    var loaded = registry.active();
    if (loaded == null) return Context.NONE;
    var model = loaded.model();
    var details =
        Map.of(
            "rank", model.artifact().parameters().rank(),
            "trainingItems", model.artifact().itemIds().length);
    Map<Long, Movie> catalog = new HashMap<>();
    candidates.forEach(m -> catalog.put(m.id(), m));
    history.forEach(m -> catalog.put(m.id(), m));
    Map<Long, Long> links = new HashMap<>();
    for (var map : loaded.mappings())
      if (catalog.containsKey(map.movieId())
          && map.matches(catalog.get(map.movieId()))
          && model.contains(map.itemId())) links.put(map.movieId(), map.itemId());
    Map<Long, Double> own = new HashMap<>();
    for (var r : reviews)
      if (links.containsKey(r.movieId())) own.put(links.get(r.movieId()), (double) r.stars());
    Map<Long, Double> scores = new HashMap<>();
    Map<Long, Integer> counts = new HashMap<>();
    if (scoreCandidates && own.size() >= MINIMUM_RATINGS) {
      var user = model.foldIn(own);
      boolean includeCounts = sparseRanking && reviews.size() <= 10 && model.artifact().ratingCounts() != null;
      for (var movie : candidates) {
        Long item = links.get(movie.id());
        if (item != null && !own.containsKey(item)) {
          scores.put(movie.id(), model.predict(user, item).orElseThrow());
          if (includeCounts) counts.put(movie.id(), model.trainingCount(item));
        }
      }
    }
    return new Context(
        loaded.id(), own.size(), links.size(), details, Map.copyOf(scores), Map.copyOf(counts));
  }

  public List<Movie> starters(
      List<Movie> candidates, List<LibraryMapper.Review> reviews, Set<Long> hidden) {
    Set<Long> excluded = new HashSet<>(hidden);
    reviews.forEach(r -> excluded.add(r.movieId()));
    var loaded = registry.active();
    Map<Long, TrainingData.Mapping> links = new HashMap<>();
    if (loaded != null) loaded.mappings().forEach(m -> links.put(m.movieId(), m));
    var pool =
        new ArrayList<>(
            candidates.stream()
                .filter(m -> !excluded.contains(m.id()))
                .filter(
                    m ->
                        loaded == null
                            || (links.containsKey(m.id())
                                && links.get(m.id()).matches(m)
                                && loaded.model().contains(links.get(m.id()).itemId())))
                .sorted(
                    Comparator.comparingInt(Movie::ratingCount)
                        .reversed()
                        .thenComparingLong(Movie::id))
                .toList());
    List<Movie> selected = new ArrayList<>();
    Map<String, Integer> genres = new HashMap<>();
    while (selected.size() < 12 && !pool.isEmpty()) {
      Movie best =
          pool.stream()
              .min(
                  Comparator.<Movie>comparingInt(
                          m ->
                              Arrays.stream(m.genres().split(","))
                                  .mapToInt(g -> genres.getOrDefault(g, 0))
                                  .sum())
                      .thenComparing(Comparator.comparingInt(Movie::ratingCount).reversed())
                      .thenComparingLong(Movie::id))
              .orElseThrow();
      selected.add(best);
      pool.remove(best);
      for (String g : best.genres().split(",")) genres.merge(g, 1, Integer::sum);
    }
    return selected;
  }
}
