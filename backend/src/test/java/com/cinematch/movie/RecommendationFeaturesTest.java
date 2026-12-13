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

  // Original map scorer retained as an independent reference for indexed vectors.
  private static double dot(Map<String, Double> a, Map<String, Double> b) {
    return a.entrySet().stream()
        .mapToDouble(e -> e.getValue() * b.getOrDefault(e.getKey(), 0.0)).sum();
  }

  @Test
  void sparseDotMatchesStreamSumIncludingMissingTermsAndRounding() {
    var random = new Random(628);
    var movies = new ArrayList<Movie>();
    Map<String, Double> profile = new HashMap<>();
    for (int i = 0; i < 500; i++) {
      var genres = new StringJoiner(",");
      for (int j = 0; j < i % 29; j++) {
        String term = i + "-" + j;
        genres.add(term);
        if (random.nextBoolean()) profile.put("g:" + term, Math.scalb(random.nextDouble(), -random.nextInt(60)));
      }
      movies.add(movie(i, genres.toString(), "", 0));
    }
    var catalog = new RecommendationFeatures().catalog(movies);
    var rows = catalog.vectors().shared();
    var scores = rows.content(profile, Map.of());
    for (int i = 0; i < movies.size(); i++) {
      assertEquals(dot(catalog.space().vector(i), profile), scores[i]);
      assertEquals(dot(catalog.space().vector(i), catalog.space().vector(1)), rows.similarity(i, 1));
    }
  }

  @Test
  void indexedContentMatchesOriginalDotsForEveryCandidateAndConcurrentProfile() throws Exception {
    var movies = IntStream.rangeClosed(1, 137)
        .mapToObj(i -> movie(i, "A" + (i % 7) + ",B" + (i % 11), "导演" + (i % 15), i * 10))
        .toList();
    var catalog = new RecommendationFeatures().catalog(movies);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var futures = new ArrayList<Future<?>>();
      for (int i = 0; i < 80; i++) {
        var likes = i % 3 == 0 ? Map.<String, Double>of()
            : Map.of("g:A" + i % 7, .625, "d:导演" + i % 15, .35, "c:CN", .08, "unknown", .7);
        var dislikes = i % 5 == 0 ? Map.<String, Double>of()
            : Map.of("g:B" + i % 11, .123, "y:202", .15, "c:CN", .025);
        futures.add(pool.submit(() -> {
          var scores = catalog.vectors().shared().content(likes, dislikes);
          assertEquals(movies.size(), scores.length);
          for (int j = 0; j < movies.size(); j++) {
            var vector = catalog.space().vector(movies.get(j).id());
            assertEquals(dot(vector, likes)
                - .8 * dot(vector, dislikes), scores[j]);
          }
        }));
      }
      for (var future : futures) future.get();
    }
  }

  @Test
  void offCapScoresAndSimilaritiesMatchFullRebuildAcrossConcurrentHistories() throws Exception {
    var movies = IntStream.rangeClosed(1, 91)
        .mapToObj(i -> movie(i, "A" + i % 11 + ",B" + i % 3 + ",C,D", "甲|乙" + i % 5, i))
        .toList();
    var catalog = new RecommendationFeatures().catalog(movies);
    try (var pool = Executors.newFixedThreadPool(4)) {
      var requests = new ArrayList<Future<?>>();
      for (int n = 0; n < 24; n++) {
        var extra = movie(200 + n, "A" + n % 11 + ",新类型" + n, "甲", 0);
        var edited = movie(5, "B" + n % 3 + ",不同", "丙", n);
        var saved = n % 2 == 0 ? List.of(extra) : List.of(extra, edited);
        requests.add(pool.submit(() -> {
          var union = new HashMap<>(catalog.space().terms());
          saved.forEach(m -> union.put(m.id(), new RecommendationFeatures.Terms(m)));
          var expected = RecommendationFeatures.Space.build(union);
          var personal = catalog.space().withHistory(saved);
          var rows = catalog.rowsFor(personal, saved, Set.of());
          var likes = expected.vector(extra.id());
          var dislikes = expected.vector(3);
          var scores = rows.content(likes, dislikes);
          for (int i = 0; i < movies.size(); i++) {
            var vector = expected.vector(movies.get(i).id());
            assertEquals(dot(vector, likes) - .8 * dot(vector, dislikes), scores[i]);
            for (int j : List.of(0, 4, 12, 40, i)) {
              assertEquals(dot(vector, expected.vector(movies.get(j).id())), rows.similarity(i, j));
            }
          }
        }));
      }
      for (var request : requests) request.get();
    }
    assertEquals(movies.get(4), catalog.space().terms().get(5L).movie());
  }

  @Test
  void publicFirstPagesNeverCachePersonalInputsOrReuseAnEditedCatalog() {
    var ranker = new RecommendationService();
    var movies = new ArrayList<>(List.of(movie(1, "A", "D", 100), movie(2, "B", "E", 200)));
    var first = ranker.rank(movies, List.of(), List.of(), List.of());
    assertSame(first, ranker.rank(List.copyOf(movies), List.of(), List.of(), List.of()));
    assertThrows(UnsupportedOperationException.class, first::clear);
    var explore = new RecommendationService.Options(true, Set.of(), 0, Set.of());
    var discovery = ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(), explore);
    assertNotSame(first, discovery);
    assertSame(discovery, ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(), explore));

    var preferred = ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of("A"), Set.of(), List.of());
    assertEquals(1, preferred.getFirst().movie().id());
    assertNotSame(preferred, ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of("A"), Set.of(), List.of()));
    var hidden = ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of(), Set.of(1L), List.of());
    assertEquals(List.of(2L), hidden.stream().map(p -> p.movie().id()).toList());
    var next = ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(),
        new RecommendationService.Options(false, Set.of(), 0, Set.of(2L)));
    assertEquals(List.of(1L), next.stream().map(p -> p.movie().id()).toList());
    var predicted = ranker.rank(
        movies, List.of(), List.of(), List.of(), List.of(), Set.of(), List.of(),
        RecommendationService.Options.DEFAULT, Map.of(1L, 5.0));
    assertTrue(predicted.getFirst().reason().contains("协同模型"));
    assertSame(first, ranker.rank(movies, List.of(), List.of(), List.of()));

    movies.set(0, movie(1, "C", "X", 999));
    var updated = ranker.rank(movies, List.of(), List.of(), List.of());
    assertEquals(movies.getFirst(), updated.getFirst().movie());
    assertEquals("B", first.getFirst().movie().genres());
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
    assertFalse(updated.space().vector(1L).containsKey("g:A"));
    assertEquals(300, updated.headThreshold());
    assertEquals(300, updated.maxPopularity());
  }

  @Test
  void compactHistoryReusesOnlyMatchingContentAndScoresLikeFullRows() {
    var first = movie(1, "A", "X", 100);
    var second = movie(2, "B", "Y", 120);
    var shared = new RecommendationFeatures().catalog(List.of(first, second)).space();
    var saved = new MovieProfile.Saved(1, "film1", 2020, "A", "X", "CN", null);
    assertSame(shared, shared.withHistory(List.of(saved)));
    for (var changed : List.of(
        new MovieProfile.Saved(1, "film1", 1990, "A", "X", "CN", null),
        new MovieProfile.Saved(1, "film1", 2020, "B", "X", "CN", null),
        new MovieProfile.Saved(1, "film1", 2020, "A", "Y", "CN", null),
        new MovieProfile.Saved(1, "film1", 2020, "A", "X", "US", null))) {
      var personal = shared.withHistory(List.of(changed));
      assertNotEquals(shared.vector(1), personal.vector(1));
      assertSame(shared.terms().get(2L), personal.terms().get(2L));
    }
    var extra = new MovieProfile.Saved(3, "film3", 2020, "B", "Z", "CN", null);
    var full = shared.withHistory(List.of(first, movie(3, "B", "Z", 140)));
    var compact = shared.withHistory(List.of(saved, extra));
    for (long id : full.terms().keySet()) assertEquals(full.vector(id), compact.vector(id));
    assertSame(shared, shared.withHistory(List.of(saved)));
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
    assertEquals(expected.terms(), personal.terms());
    for (long id : expected.terms().keySet()) assertEquals(expected.vector(id), personal.vector(id));
    assertNotEquals(shared.space().vector(1L), personal.vector(1L));
    assertSame(shared.space().terms().get(1L), personal.terms().get(1L));
    assertSame(shared, cache.catalog(candidates));
    assertEquals(second, shared.space().terms().get(2L).movie());
    assertFalse(shared.space().terms().containsKey(3L));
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
                  assertEquals(Set.of(1L, extra.id()), personal.terms().keySet());
                }));
      }
      for (var request : requests) request.get();
    }
    assertEquals(Set.of(1L), cache.catalog(candidates).space().terms().keySet());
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
