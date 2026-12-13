package com.cinematch.movie;

import com.cinematch.library.LibraryMapper;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/** Bounded content / neighbor hybrid, with an explicit cold-start fallback. */
@Service
public class RecommendationService {
  public record Pick(Movie movie, String reason, boolean exploration) {}

  public record Options(int discoverySlots, Set<String> genres, int maxRuntime, Set<Long> skipped) {
    public static final Options DEFAULT = new Options(false, Set.of(), 0, Set.of());

    public Options {
      if (!Set.of(0, 2, 6).contains(discoverySlots))
        throw new IllegalArgumentException("Invalid discovery quota");
    }

    public Options(boolean explore, Set<String> genres, int maxRuntime, Set<Long> skipped) {
      this(explore ? 6 : 0, genres, maxRuntime, skipped);
    }

    // Two-slot mode is retained for reproducible offline experiments, not exposed by the API.
    public boolean explore() {
      return discoverySlots == 6;
    }

    private boolean publicFirstPage() {
      return (discoverySlots == 0 || discoverySlots == 6)
          && genres.isEmpty() && maxRuntime == 0 && skipped.isEmpty();
    }
  }

  private final RecommendationFeatures features = new RecommendationFeatures();
  private record PublicOrder(RecommendationFeatures.Pool pool, boolean explore) {}

  // Only the two unfiltered, anonymous first pages. Never cache a request ID or user context.
  private final CatalogReads<PublicOrder, List<Pick>> publicOrders =
      new CatalogReads<>(2, Duration.ofMinutes(5).toNanos(), System::nanoTime);

  record Scores(
      Map<Long, Double> collaborative,
      Map<Long, Double> predictions,
      double modelWeight,
      Map<Long, Double> adjustments,
      boolean boostTail) {
    private boolean neutral() {
      return collaborative.isEmpty() && predictions.isEmpty() && adjustments.isEmpty() && !boostTail;
    }
  }

  int headThreshold(List<Movie> candidates) {
    return features.catalog(candidates).headThreshold();
  }

  private record Scored(
      Movie movie,
      double score,
      RecommendationFeatures.Terms terms,
      double content,
      double neighbor,
      boolean modelReason,
      int index) {
    boolean withinDirectorLimit(Map<String, Integer> selected) {
      for (String director : terms.directors())
        if (selected.getOrDefault(director, 0) >= 2) return false;
      return true;
    }
  }

  public List<Pick> rank(
      List<Movie> candidates,
      List<Movie> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews) {
    return rank(candidates, saved, entries, reviews, List.of(), Set.of(), List.of());
  }

  public List<Pick> rank(
      List<Movie> candidates,
      List<Movie> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      List<LibraryMapper.Signal> peers) {
    return rank(
        candidates, saved, entries, reviews, preferredGenres, hidden, peers, Options.DEFAULT);
  }

  public List<Pick> rank(
      List<Movie> candidates,
      List<Movie> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      List<LibraryMapper.Signal> peers,
      Options options) {
    return rank(
        candidates, saved, entries, reviews, preferredGenres, hidden, peers, options, Map.of());
  }

  public List<Pick> rank(
      List<Movie> candidates,
      List<Movie> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      List<LibraryMapper.Signal> peers,
      Options options,
      Map<Long, Double> modelPredictions) {
    return rank(
        candidates,
        saved,
        entries,
        reviews,
        preferredGenres,
        hidden,
        peers,
        options,
        modelPredictions,
        com.cinematch.recommender.ModelPersonalizer.MODEL_WEIGHT);
  }

  /** Explicit weight overload supports validation without changing the deployed default. */
  public List<Pick> rank(
      List<Movie> candidates,
      List<Movie> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      List<LibraryMapper.Signal> peers,
      Options options,
      Map<Long, Double> modelPredictions,
      double modelWeight) {
    return rankWithScores(
        candidates, saved, entries, reviews, preferredGenres, hidden, options,
        new Scores(NeighborService.score(reviews, peers), modelPredictions, modelWeight, Map.of(), false));
  }

  List<Pick> rankWithScores(
      List<Movie> candidates,
      List<? extends MovieProfile> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      Options options,
      Scores scores) {
    if (!Double.isFinite(scores.modelWeight()) || scores.modelWeight() < 0 || scores.modelWeight() > 10)
      throw new IllegalArgumentException("Invalid model weight");
    if (saved.isEmpty() && entries.isEmpty() && reviews.isEmpty() && preferredGenres.isEmpty()
        && hidden.isEmpty() && options.publicFirstPage() && scores.neutral()) {
      var key = new PublicOrder(new RecommendationFeatures.Pool(candidates), options.explore());
      return publicOrders.get(key, () -> compute(
          key.pool().movies(), List.of(), List.of(), List.of(), List.of(), Set.of(),
          new Options(key.explore(), Set.of(), 0, Set.of()),
          new Scores(Map.of(), Map.of(), 0, Map.of(), false)));
    }
    return compute(candidates, saved, entries, reviews, preferredGenres, hidden, options, scores);
  }

  private List<Pick> compute(
      List<Movie> candidates,
      List<? extends MovieProfile> saved,
      List<LibraryMapper.Entry> entries,
      List<LibraryMapper.Review> reviews,
      List<String> preferredGenres,
      Set<Long> hidden,
      Options options,
      Scores scores) {
    double modelWeight = scores.modelWeight();
    Map<Long, Integer> ratings = new HashMap<>();
    reviews.forEach(r -> ratings.put(r.movieId(), r.stars()));
    Map<Long, String> statuses = new HashMap<>();
    entries.forEach(e -> statuses.put(e.movieId(), e.status()));
    Set<Long> excluded = new HashSet<>(hidden);
    excluded.addAll(statuses.keySet());
    excluded.addAll(ratings.keySet());
    excluded.addAll(options.skipped());
    var catalog = features.catalog(candidates);
    var space = catalog.space().withHistory(saved);
    Map<String, Double> positive = new HashMap<>(),
        negative = new HashMap<>(),
        genreAffinity = new HashMap<>(),
        directorAffinity = new HashMap<>();
    for (var m : saved) {
      Integer stars = ratings.get(m.id());
      double weight =
          stars != null ? (stars - 3) : "WATCHLIST".equals(statuses.get(m.id())) ? .45 : .1;
      if (weight == 0) continue;
      var target = weight > 0 ? positive : negative;
      space.vector(m.id()).forEach((f, v) -> target.merge(f, Math.abs(weight) * v, Double::sum));
      var terms = space.terms().get(m.id());
      terms.genres().forEach(g -> genreAffinity.merge(g, weight, Double::sum));
      terms.directors().forEach(d -> directorAffinity.merge(d, weight, Double::sum));
    }
    for (String g : options.genres().isEmpty() ? preferredGenres : options.genres()) {
      positive.merge("g:" + g, 1.25, Double::sum);
      genreAffinity.merge(g, 1.25, Double::sum);
    }
    RecommendationFeatures.normalize(positive);
    RecommendationFeatures.normalize(negative);
    // An explicit genre with no viewing history is a starting point, not a strong taste model.
    boolean contextualColdStart =
        ratings.isEmpty() && statuses.isEmpty() && !options.genres().isEmpty();
    var rows = catalog.rowsFor(space, saved, excluded);
    double[] contentScores = positive.isEmpty() && negative.isEmpty()
        ? null : rows.content(positive, negative);
    List<Scored> remaining = new ArrayList<>(candidates.size());
    for (int i = 0; i < catalog.movies().size(); i++) {
      Movie m = catalog.movies().get(i);
      if (excluded.contains(m.id())) continue;
      if (options.maxRuntime() > 0 && (m.runtime() <= 0 || m.runtime() > options.maxRuntime()))
        continue;
      var terms = catalog.space().terms().get(m.id());
      if (!options.genres().isEmpty() && Collections.disjoint(terms.genres(), options.genres()))
        continue;
      double content = contentScores == null ? 0 : contentScores[i];
      double neighbor = scores.collaborative().getOrDefault(m.id(), 0.0);
      double quality =
          (m.rating() * Math.max(0, m.ratingCount()) + 7.5 * 1000)
              / (Math.max(0, m.ratingCount()) + 1000.0)
              / 10;
      double score =
          contextualColdStart
              ? .85 * quality + .15 * content
              : .30 * quality + .70 * content + .65 * neighbor;
      Double prediction = scores.predictions().get(m.id());
      if (prediction != null) {
        score += modelWeight * (prediction - 3) / 2;
        score += scores.adjustments().getOrDefault(m.id(), 0.0);
      }
      boolean modelReason = modelWeight > 0 && prediction != null && prediction >= 3.5;
      remaining.add(
          new Scored(m, score, terms, content, neighbor, modelReason, i));
    }
    var ranking = new Reranker(remaining, rows, catalog.headThreshold(), catalog.maxPopularity());
    return ranking.select(
        options, scores.boostTail(), item -> reason(item, genreAffinity, directorAffinity, negative.isEmpty()));
  }

  private static String reason(
      Scored item,
      Map<String, Double> genreAffinity,
      Map<String, Double> directorAffinity,
      boolean noDislikes) {
    if (item.modelReason) return "根据你的评分，协同模型发现了这部电影";
    if (item.neighbor > .15) return "与你评分相近的影迷也喜欢";
    if (item.content > 0) {
      var terms = item.terms;
      // Terms are sorted. Keep the first genre on ties and the first matching director.
      String best = null;
      double highest = 0;
      for (String genre : terms.genres()) {
        double affinity = genreAffinity.getOrDefault(genre, 0.0);
        if (affinity > highest) {
          best = genre;
          highest = affinity;
        }
      }
      if (best != null) return "因为你偏爱" + best + "电影";
      for (String director : terms.directors())
        if (directorAffinity.getOrDefault(director, 0.0) > 0) return "延续你喜欢的导演：" + director;
    }
    return noDislikes ? "从值得一看的电影开始" : "换一种故事，也许更合你意";
  }

  /** Per-request MMR search. Similarity penalties only grow as more films are selected. */
  private static final class Reranker {
    private static final double MAX_BONUS = .08;
    private static final double SIMILARITY_WEIGHT = .08;
    private final List<Scored> remaining;
    private final CandidateVectors.Rows rows;
    private final int headThreshold;
    private final double logPopularity;
    private final List<Scored> selected = new ArrayList<>(12);
    private final Map<String, Integer> directors = new HashMap<>();
    private final double[] maxSimilarity;
    private final int[] compared;

    Reranker(List<Scored> remaining, CandidateVectors.Rows rows, int headThreshold, int maxPopularity) {
      this.rows = rows;
      remaining.sort(
          Comparator.comparingDouble(Scored::score)
              .reversed()
              .thenComparingLong(item -> item.movie.id()));
      this.remaining = remaining;
      this.headThreshold = headThreshold;
      logPopularity = Math.log1p(maxPopularity);
      maxSimilarity = new double[rows.size()];
      compared = new int[rows.size()];
    }

    List<Pick> select(Options options, boolean boostTail, Function<Scored, String> reason) {
      List<Pick> picks = new ArrayList<>(12);
      while (picks.size() < 12 && !remaining.isEmpty()) {
        int slot = picks.size();
        boolean explorationSlot =
            options.explore()
                ? slot % 2 == 1
                : options.discoverySlots() == 2 && (slot == 5 || slot == 10);
        // The first eligible film has the highest relevance. Relax only if none qualify.
        int first = 0;
        while (first < remaining.size() && !remaining.get(first).withinDirectorLimit(directors))
          first++;
        boolean relax = first == remaining.size();
        if (relax) first = 0;
        int winner = -1;
        if (explorationSlot) {
          double minScore = remaining.get(first).score - (options.explore() ? .35 : .18);
          winner = findBest(first, relax, true, minScore, MAX_BONUS);
        }
        boolean exploring = winner >= 0;
        if (!exploring) {
          // Preserve the first eleven choices and cap the last position's relevance trade-off.
          double bonus = boostTail && slot == 11 ? RankingPolicy.TAIL_BONUS : 0;
          winner = findBest(first, relax, false, Double.NEGATIVE_INFINITY, bonus);
        }
        Scored item = remaining.remove(winner);
        item.terms.directors().forEach(d -> directors.merge(d, 1, Integer::sum));
        selected.add(item);
        picks.add(new Pick(item.movie, reason.apply(item), exploring));
      }
      return List.copyOf(picks);
    }

    private int findBest(int first, boolean relax, boolean explore, double minScore, double maxBonus) {
      int winner = -1;
      double bestScore = Double.NEGATIVE_INFINITY;
      for (int i = first; i < remaining.size(); i++) {
        var item = remaining.get(i);
        // No later film can exceed this bound. Equality can still win on movie ID.
        if (item.score < minScore || item.score + maxBonus < bestScore) break;
        if (!relax && !item.withinDirectorLimit(directors)) continue;
        double bonus = 0;
        if (maxBonus > 0) {
          if (RankingPolicy.isTail(item.movie, headThreshold)) {
            bonus = explore ? maxBonus * (1 - Math.log1p(item.movie.ratingCount()) / logPopularity)
                            : maxBonus;
          } else if (explore) continue;
        }
        int k = item.index;
        double adjusted = item.score - SIMILARITY_WEIGHT * maxSimilarity[k] + bonus;
        // Catch up only while this film can still win. Ineligible films may re-enter later.
        boolean winsTie = winner < 0 || item.movie.id() < remaining.get(winner).movie.id();
        while ((adjusted > bestScore || (adjusted == bestScore && winsTie))
            && compared[k] < selected.size()) {
          var prior = selected.get(compared[k]++);
          maxSimilarity[k] = Math.max(maxSimilarity[k], rows.similarity(k, prior.index));
          adjusted = item.score - SIMILARITY_WEIGHT * maxSimilarity[k] + bonus;
        }
        if (winner < 0 || adjusted > bestScore || (adjusted == bestScore && winsTie)) {
          winner = i;
          bestScore = adjusted;
        }
      }
      return winner;
    }
  }
}
