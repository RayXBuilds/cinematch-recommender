package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class RelatedMoviesTest {
  private static Movie movie(long id, String genres, double rating) {
    return new Movie(
        id, "电影" + id, "", 2020, genres, 90, rating, 100, "导演", "中国", "", "", "", false,
        "demo", null, null, null);
  }

  @Test
  void ranksByExactSharedGenresThenRatingThenIdAndExcludesSource() {
    var source = movie(1, "动作,喜剧", 10);
    var pool =
        List.of(
            movie(2, "喜剧片", 10),
            movie(3, "爱情", 9),
            movie(4, "冒险,喜剧", 7),
            movie(5, "动作", 7),
            movie(6, "喜剧", 8),
            movie(7, "动作,喜剧", 5),
            movie(8, "喜剧,爱情,动作", 6),
            movie(1, "动作,喜剧", 9),
            movie(9, "动作", 7),
            movie(10, "喜剧", 7));
    var expected = List.of(8L, 7L, 6L, 4L, 5L, 9L);
    for (var candidates : List.of(pool, pool.reversed()))
      assertEquals(expected, RelatedMovies.select(source, candidates).stream().map(Movie::id).toList());
  }

  @Test
  void fallsBackToRatingForDisjointGenresAndUsesOnlyCurrentCandidates() {
    var source = movie(42, "剧情", 8);
    var first = movie(1, "喜剧", 7);
    var second = movie(2, "动作", 9);
    assertEquals(List.of(second, first), RelatedMovies.select(source, List.of(first, second)));
    assertEquals(List.of(first), RelatedMovies.select(source, List.of(first)));
    assertTrue(RelatedMovies.select(source, List.of(source)).isEmpty());
    assertTrue(RelatedMovies.select(source, List.of()).isEmpty());
  }

  @Test
  void tiesAtTheCatalogLimitKeepTheSixSmallestEligibleIds() {
    var candidates = LongStream.rangeClosed(1, 5000).mapToObj(i -> movie(i, "悬疑", 8)).toList();
    var result = RelatedMovies.select(candidates.getFirst(), candidates.reversed());
    assertEquals(candidates.subList(1, 7), result);
  }
}
