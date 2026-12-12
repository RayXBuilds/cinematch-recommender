package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RecommendationFeaturesTest {
  private static Movie movie(long id, String genres, String director, int popularity) {
    return new Movie(
        id, "film" + id, "", 2020, genres, 90, 8, popularity, director, "CN", "", "", "", false,
        "demo", null, null, null);
  }

  @Test
  void catalogReusesTokensAndRebuildsWhenTheSameListChanges() {
    var cache = new RecommendationFeatures();
    var first = movie(1, "B, A|B / C", "乙、甲", 100);
    var candidates = new ArrayList<>(List.of(first));
    var original = cache.catalog(candidates);
    assertSame(original, cache.catalog(List.of(first)));
    assertSame(original.space(), original.space().withHistory(List.of(first)));
    assertEquals(List.of("A", "B", "C"), original.space().terms().get(1L).genres());
    assertEquals(List.of("乙", "甲"), original.space().terms().get(1L).directors());
    candidates.set(0, movie(1, "D", "E", 300));
    var updated = cache.catalog(candidates);
    assertNotSame(original, updated);
    assertEquals(first, original.movies().getFirst());
    assertFalse(updated.space().vectors().get(1L).containsKey("g:A"));
    assertEquals(300, updated.headThreshold());
    assertEquals(300, updated.maxPopularity());
  }

  @Test
  void privateHistoryReweightsTheUnionWithoutReplacingThePublicSnapshot() {
    var cache = new RecommendationFeatures();
    var first = movie(1, "A,B", "D", 100);
    var second = movie(2, "A", "E", 200);
    var edited = movie(2, "C", "E", 200);
    var extra = movie(3, "B", "D", 300);
    var candidates = List.of(first, second);
    var shared = cache.catalog(candidates);
    var personal = shared.space().withHistory(List.of(edited, extra));
    var expected = new RecommendationFeatures().catalog(List.of(first, edited, extra)).space();
    assertEquals(expected.vectors(), personal.vectors());
    assertNotEquals(shared.space().vectors().get(1L), personal.vectors().get(1L));
    assertSame(shared.space().terms().get(1L), personal.terms().get(1L));
    assertSame(shared, cache.catalog(candidates));
    assertEquals(second, shared.space().terms().get(2L).movie());
    assertFalse(shared.space().vectors().containsKey(3L));
  }

  @Test
  void concurrentRequestsNeverSeeEachOthersOffCapHistory() throws Exception {
    var cache = new RecommendationFeatures();
    var candidates = List.of(movie(1, "A", "X", 100));
    try (var executor = Executors.newFixedThreadPool(4)) {
      List<Future<?>> requests = new ArrayList<>();
      for (int id = 2; id <= 41; id++) {
        var extra = movie(id, "B", "Y", id);
        requests.add(
            executor.submit(
                () -> {
                  var personal = cache.catalog(candidates).space().withHistory(List.of(extra));
                  assertEquals(Set.of(1L, extra.id()), personal.vectors().keySet());
                }));
      }
      for (var request : requests) request.get();
    }
    assertEquals(Set.of(1L), cache.catalog(candidates).space().vectors().keySet());
  }

  @Test
  void incrementalSimilarityRetainsOrderingWhenDirectorLimitRelaxesAfterFourPicks() {
    var candidates =
        IntStream.rangeClosed(1, 18)
            .mapToObj(i -> movie(i, i % 2 == 0 ? "A" : "B", i % 5 == 0 ? "E" : "D", i * 200))
            .toList();
    // Reference order from the original exhaustive comparison with all previously selected films.
    var picks =
        new RecommendationService()
            .rank(
                candidates, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(),
                new RecommendationService.Options(true, Set.of(), 0, Set.of()));
    assertEquals(
        List.of(18L, 5L, 17L, 10L, 16L, 1L, 15L, 2L, 14L, 3L, 13L, 4L),
        picks.stream().map(p -> p.movie().id()).toList());
    for (int i = 0; i < picks.size(); i++) assertEquals(i % 2 == 1, picks.get(i).exploration());
  }

  @Test
  void concurrentPoolsWithTheSameIdsUseDistinctBoundedSnapshots() throws Exception {
    var cache = new RecommendationFeatures();
    var pools = List.of(
        List.of(movie(1, "A", "X", 100)),
        List.of(movie(1, "B", "Y", 100)),
        List.of(movie(1, "C", "Z", 100)));
    try (var executor = Executors.newFixedThreadPool(6)) {
      var jobs = IntStream.range(0, 60)
          .mapToObj(i -> executor.submit(() -> cache.catalog(pools.get(i % 3))))
          .toList();
      for (int i = 0; i < jobs.size(); i++) {
        var result = jobs.get(i).get();
        assertEquals(pools.get(i % 3), result.movies());
        assertSame(jobs.get(i % 3).get(), result);
      }
    }
    var oldest = cache.catalog(pools.get(0));
    cache.catalog(pools.get(1));
    cache.catalog(pools.get(2));
    cache.catalog(List.of(movie(1, "D", "W", 100)));
    assertNotSame(oldest, cache.catalog(pools.get(0)));
  }

  @Test
  void equalAdjustedScoresStillConsiderLaterFilmsWithSmallerIds() {
    // With only a genre vector, films 1 and 3 have similarity 1. Their model boost is
    // exactly the diversity penalty, so film 2 ties film 3 after the first selection.
    var candidates =
        IntStream.rangeClosed(1, 3)
            .mapToObj(
                i -> new Movie(
                    i, "film" + i, "", 0, i == 2 ? "B" : "A", 90, 8, 0, "", "", "", "", "",
                    false, "demo", null, null, null))
            .toList();
    var picks =
        new RecommendationService()
            .rank(
                candidates, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(),
                RecommendationService.Options.DEFAULT, Map.of(1L, 5.0, 3L, 5.0), .08);
    assertEquals(List.of(1L, 2L, 3L), picks.stream().map(p -> p.movie().id()).toList());
    assertEquals("从值得一看的电影开始", picks.get(1).reason());
    assertEquals("根据你的评分，协同模型发现了这部电影", picks.get(2).reason());
  }

  @Test
  void explorationBonusCanPromoteALowerRelevanceFilm() {
    var candidates =
        List.of(movie(1, "A", "X", 10000), movie(2, "B", "Y", 3000), movie(3, "C", "Z", 20));
    var service = new RecommendationService();
    var picks =
        service.rank(
            candidates, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(),
            new RecommendationService.Options(true, Set.of(), 0, Set.of()));
    assertEquals(List.of(1L, 3L, 2L), picks.stream().map(p -> p.movie().id()).toList());
    assertTrue(picks.get(1).exploration());
    assertFalse(picks.get(2).exploration());
  }
}
