package com.cinematch.recommender;

import com.cinematch.library.LibraryMapper;
import com.cinematch.movie.Movie;
import com.cinematch.movie.MovieProfile;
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
      List<Movie> candidates, List<? extends MovieProfile> history, List<LibraryMapper.Review> reviews) {
    return prepare(candidates, history, reviews, false);
  }

  public Context context(
      List<Movie> candidates, List<? extends MovieProfile> history, List<LibraryMapper.Review> reviews) {
    return prepare(candidates, history, reviews, true);
  }

  private Context prepare(
      List<Movie> candidates,
      List<? extends MovieProfile> history,
      List<LibraryMapper.Review> reviews,
      boolean scoreCandidates) {
    var loaded = registry.active();
    if (loaded == null) return Context.NONE;
    var model = loaded.model();
    var details =
        Map.of(
            "rank", model.artifact().parameters().rank(),
            "trainingItems", model.artifact().itemIds().length);
    Map<Long, MovieProfile> catalog = new HashMap<>();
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

  public List<Movie> starters(List<Movie> candidates, Set<Long> excluded) {
    var loaded = registry.active();
    Map<Long, TrainingData.Mapping> links = new HashMap<>();
    if (loaded != null) loaded.mappings().forEach(m -> links.put(m.movieId(), m));
    // Every film in one genre combination receives the same penalty each round.
    // Only its most popular remaining member can win the tie-break.
    var groups = new HashMap<String, StarterGroup>();
    for (var movie : candidates) {
      if (excluded.contains(movie.id())) continue;
      if (loaded != null) {
        var link = links.get(movie.id());
        if (link == null || !link.matches(movie) || !loaded.model().contains(link.itemId())) continue;
      }
      groups.computeIfAbsent(movie.genres(), StarterGroup::new).movies.add(movie);
    }
    var selected = new ArrayList<Movie>(12);
    var counts = new HashMap<String, Integer>();
    while (selected.size() < 12 && !groups.isEmpty()) {
      StarterGroup best = null;
      int lowest = Integer.MAX_VALUE;
      for (var group : groups.values()) {
        int penalty = 0;
        for (String genre : group.genres) penalty += counts.getOrDefault(genre, 0);
        if (best == null || penalty < lowest || (penalty == lowest
            && POPULARITY.compare(group.movies.element(), best.movies.element()) < 0)) {
          best = group;
          lowest = penalty;
        }
      }
      var chosen = best.movies.remove();
      selected.add(chosen);
      for (String genre : best.genres) counts.merge(genre, 1, Integer::sum);
      if (best.movies.isEmpty()) groups.remove(chosen.genres());
    }
    return selected;
  }

  private static final Comparator<Movie> POPULARITY =
      Comparator.comparingInt(Movie::ratingCount).reversed().thenComparingLong(Movie::id);

  private static final class StarterGroup {
    final String[] genres;
    final PriorityQueue<Movie> movies = new PriorityQueue<>(POPULARITY);

    StarterGroup(String genres) {
      this.genres = genres.split(",");
    }
  }
}
