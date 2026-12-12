package com.cinematch.movie;

import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** Shared immutable candidate pools. Any extra history belongs to the current request. */
final class RecommendationFeatures {
  private static final Pattern SEPARATOR = Pattern.compile("[,/、|]");
  private final CatalogReads<Pool, Catalog> catalogs =
      new CatalogReads<>(3, Duration.ofMinutes(5).toNanos(), System::nanoTime);

  private record Pool(List<Movie> movies) {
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

  record Terms(Movie movie, List<String> genres, List<String> directors, List<String> countries) {
    Terms(Movie movie) {
      this(movie, tokens(movie.genres()), tokens(movie.director()), tokens(movie.country()));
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

    Map<String, Double> vector(Map<String, Double> genreWeights) {
      Map<String, Double> values = new HashMap<>();
      genres.forEach(g -> values.put("g:" + g, genreWeights.get(g)));
      directors.forEach(d -> values.put("d:" + d, .85));
      countries.forEach(c -> values.put("c:" + c, .15));
      if (movie.releaseYear() > 0) values.put("y:" + (movie.releaseYear() / 10), .2);
      normalize(values);
      return Map.copyOf(values);
    }
  }

  record Space(Map<Long, Terms> terms, Map<Long, Map<String, Double>> vectors) {
    static Space build(Map<Long, Terms> terms) {
      Map<String, Double> weights = new HashMap<>();
      for (Terms movie : terms.values())
        movie.genres().forEach(g -> weights.merge(g, 1.0, Double::sum));
      weights.replaceAll((g, count) -> 1 + Math.log((terms.size() + 1.0) / (count + 1.0)) * .35);
      Map<Long, Map<String, Double>> vectors = new HashMap<>();
      terms.forEach((id, movie) -> vectors.put(id, movie.vector(weights)));
      return new Space(Map.copyOf(terms), Map.copyOf(vectors));
    }

    Space withHistory(List<Movie> saved) {
      Map<Long, Terms> merged = terms;
      for (Movie movie : saved) {
        Terms entry = merged.get(movie.id());
        if (entry != null && entry.movie().equals(movie)) continue;
        if (merged == terms) merged = new HashMap<>(terms);
        merged.put(movie.id(), new Terms(movie));
      }
      // Off-cap or changed movies can affect every genre weight. Reuse tokens, not stale vectors.
      return merged == terms ? this : build(merged);
    }
  }

  record Catalog(List<Movie> movies, Space space, int headThreshold, int maxPopularity) {}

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
    return new Catalog(movies, Space.build(terms), head, max);
  }

  static void normalize(Map<String, Double> vector) {
    double norm = Math.sqrt(vector.values().stream().mapToDouble(v -> v * v).sum());
    if (norm > 0) vector.replaceAll((key, value) -> value / norm);
  }
}
