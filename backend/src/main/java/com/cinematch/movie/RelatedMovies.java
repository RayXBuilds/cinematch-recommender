package com.cinematch.movie;

import java.util.*;

/** Rank only public candidates, including zero-overlap titles when the pool is small. */
final class RelatedMovies {
  private static final int LIMIT = 6;

  private record Match(Movie movie, int overlap) {}

  private static final Comparator<Match> ORDER =
      Comparator.comparingInt(Match::overlap)
          .reversed()
          .thenComparing(Comparator.comparingDouble((Match m) -> m.movie().rating()).reversed())
          .thenComparingLong(m -> m.movie().id());

  private RelatedMovies() {}

  static List<Movie> select(Movie source, List<Movie> candidates) {
    var genres = Set.of(source.genres().split(","));
    // Keep the weakest retained match at the head. Compare scores, never split inside a sort.
    var best = new PriorityQueue<Match>(LIMIT, ORDER.reversed());
    for (var movie : candidates) {
      if (movie.id() == source.id()) continue;
      int overlap = 0;
      for (var genre : movie.genres().split(",")) if (genres.contains(genre)) overlap++;
      var match = new Match(movie, overlap);
      if (best.size() == LIMIT) {
        if (ORDER.compare(match, best.element()) >= 0) continue;
        best.remove();
      }
      best.add(match);
    }
    return best.stream().sorted(ORDER).map(Match::movie).toList();
  }
}
