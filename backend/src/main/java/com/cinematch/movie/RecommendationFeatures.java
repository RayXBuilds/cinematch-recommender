package com.cinematch.movie;

import java.time.Duration;
import java.util.*;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

/** Shared immutable candidate pools. Any extra history belongs to the current request. */
final class RecommendationFeatures {
  private static final Pattern SEPARATOR = Pattern.compile("[,/、|]");
  private final CatalogReads<Pool, Catalog> catalogs =
      new CatalogReads<>(3, Duration.ofMinutes(5).toNanos(), System::nanoTime);

  record Pool(List<Movie> movies) {
    Pool {
      movies = List.copyOf(movies);
    }

    // Never hash every synopsis on a cache hit. Record equality still checks the entire list.
    @Override
    public int hashCode() {
      int n = movies.size();
      return n == 0 ? 0 : 31 * n + Long.hashCode(movies.get(n / 2).id());
    }
  }

  record Terms(MovieProfile movie, List<String> genres, List<String> directors, List<String> countries) {
    Terms(MovieProfile movie) {
      this(movie, tokens(movie.genres()), tokens(movie.director()), tokens(movie.country()));
    }

    // A full candidate and a saved projection are different record types. Only these
    // fields determine the vector. Model identity is checked separately on the fresh row.
    boolean sameFeatures(MovieProfile other) {
      return movie.releaseYear() == other.releaseYear()
          && Objects.equals(movie.genres(), other.genres())
          && Objects.equals(movie.director(), other.director())
          && Objects.equals(movie.country(), other.country());
    }

    private static List<String> tokens(String value) {
      if (value == null || value.isBlank()) return List.of();
      var sorted = new TreeSet<String>();
      for (String part : SEPARATOR.split(value)) {
        String token = part.strip();
        if (!token.isEmpty()) sorted.add(token);
      }
      return List.copyOf(sorted);
    }

    Map<String, Double> raw(Map<String, Double> genreWeights) {
      Map<String, Double> values = new HashMap<>();
      genres.forEach(g -> values.put("g:" + g, genreWeights.get(g)));
      directors.forEach(d -> values.put("d:" + d, .85));
      countries.forEach(c -> values.put("c:" + c, .15));
      if (movie.releaseYear() > 0) values.put("y:" + (movie.releaseYear() / 10), .2);
      return values;
    }

    Map<String, Double> vector(Map<String, Double> genreWeights) {
      var values = raw(genreWeights);
      normalize(values);
      return Map.copyOf(values);
    }
  }

  record Space(
      Map<Long, Terms> terms,
      Map<String, Double> genreWeights,
      LongFunction<Map<String, Double>> lookup) {
    Map<String, Double> vector(long id) {
      return lookup.apply(id);
    }

    private static Map<String, Double> weightsFor(Map<Long, Terms> terms) {
      Map<String, Double> weights = new HashMap<>();
      for (Terms movie : terms.values())
        movie.genres().forEach(g -> weights.merge(g, 1.0, Double::sum));
      weights.replaceAll((g, count) -> 1 + Math.log((terms.size() + 1.0) / (count + 1.0)) * .35);
      return Map.copyOf(weights);
    }

    static Space build(Map<Long, Terms> terms) {
      var weights = weightsFor(terms);
      Map<Long, Map<String, Double>> vectors = new HashMap<>();
      terms.forEach((id, movie) -> vectors.put(id, movie.vector(weights)));
      return new Space(Map.copyOf(terms), weights, Map.copyOf(vectors)::get);
    }

    Space withHistory(List<? extends MovieProfile> saved) {
      Map<Long, Terms> merged = terms;
      for (var movie : saved) {
        Terms entry = merged.get(movie.id());
        if (entry != null && entry.sameFeatures(movie)) continue;
        if (merged == terms) merged = new HashMap<>(terms);
        merged.put(movie.id(), new Terms(movie));
      }
      if (merged == terms) return this;
      // Only the history profile normally needs map vectors. Memoize within this request.
      var union = Map.copyOf(merged);
      var weights = weightsFor(union);
      var vectors = new HashMap<Long, Map<String, Double>>();
      return new Space(union, weights,
          id -> vectors.computeIfAbsent(id, key -> union.get(key).vector(weights)));
    }
  }

  record Catalog(List<Movie> movies, Space space, CandidateVectors vectors,
                 int headThreshold, int maxPopularity) {
    CandidateVectors.Rows rowsFor(Space personal, List<? extends MovieProfile> saved, Set<Long> excluded) {
      if (personal == space) return vectors.shared();
      for (var movie : saved) {
        // Edited rows can have a different feature set. Normally all saved IDs are excluded.
        if (excluded.contains(movie.id())) continue;
        var original = space.terms().get(movie.id());
        if (original != null && original != personal.terms().get(movie.id()))
          return new CandidateVectors(movies, personal).shared();
      }
      return vectors.reweighted(personal.genreWeights());
    }
  }

  Catalog catalog(List<Movie> candidates) {
    var pool = new Pool(candidates);
    return catalogs.get(pool, () -> rebuild(pool.movies()));
  }

  private static Catalog rebuild(List<Movie> movies) {
    Map<Long, Terms> terms = new HashMap<>();
    for (Movie movie : movies) terms.put(movie.id(), new Terms(movie));
    int[] popularity = movies.stream().mapToInt(Movie::ratingCount).sorted().toArray();
    int head = popularity.length == 0 ? 0 : popularity[(int) (popularity.length * .8)];
    int max = popularity.length == 0 ? 1 : Math.max(1, popularity[popularity.length - 1]);
    var space = Space.build(terms);
    return new Catalog(movies, space, new CandidateVectors(movies, space), head, max);
  }

  static void normalize(Map<String, Double> vector) {
    double norm = Math.sqrt(vector.values().stream().mapToDouble(v -> v * v).sum());
    if (norm > 0) vector.replaceAll((key, value) -> value / norm);
  }
}
