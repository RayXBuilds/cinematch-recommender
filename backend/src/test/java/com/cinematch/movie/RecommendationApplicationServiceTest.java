package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.auth.ProfileMapper;
import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.*;
import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RecommendationApplicationServiceTest {
  private static Movie movie(long id) {
    return new Movie(
        id, "电影" + id, "Movie", 2000, "剧情", 90, 8, 100, "导演", "中国", "简介", "/p", "/b",
        false, "demo", null, null, null);
  }

  private static final List<LibraryMapper.Review> REVIEWS =
      List.of(
          new LibraryMapper.Review(1, 5, ""),
          new LibraryMapper.Review(2, 1, ""),
          new LibraryMapper.Review(3, 3, ""));

  @Test
  void onlyLoadsNeighborsOnceThreeRatingsCanContribute() {
    var catalog = mock(CatalogCache.class);
    var library = mock(LibraryMapper.class);
    var profiles = mock(ProfileMapper.class);
    var neighbors = mock(NeighborMapper.class);
    var registry = mock(ModelRegistry.class);
    var service =
        new RecommendationApplicationService(
            catalog,
            library,
            profiles,
            new NeighborService(library, neighbors),
            mock(FeedbackMapper.class),
            new ModelPersonalizer(registry),
            new RecommendationService(),
            mock(RecommendationObservation.class), new RankingPolicy("", "", false));
    when(catalog.candidates()).thenReturn(List.of(movie(4)));
    when(profiles.preferences(7L)).thenReturn(new ProfileMapper.Preferences("", true));
    when(library.ratingSummaries(7L)).thenReturn(REVIEWS.subList(0, 2)).thenReturn(REVIEWS);

    var sparse = service.recommend(7L, RecommendationService.Options.DEFAULT);
    assertEquals(4L, sparse.picks().getFirst().movie().id());
    verify(neighbors, never()).profiles(anyLong());
    verify(catalog).candidates();
    verify(registry).active();
    service.recommend(7L, RecommendationService.Options.DEFAULT);
    verify(neighbors).profiles(7L);
    verify(library, never()).reviews(anyLong());
  }

  @Test
  void sparseOverlapFetchesAtMostFortyHistoriesAndDenseOverlapUsesOneRead() {
    var library = mock(LibraryMapper.class);
    var mapper = mock(NeighborMapper.class);
    var neighbors = new NeighborService(library, mapper);
    when(library.ratingSummaries(7L)).thenReturn(REVIEWS);
    var ids = LongStream.rangeClosed(100, 299).boxed().toList();
    var sparse = ids.stream().map(id -> new NeighborMapper.Profile(id, 1, 250, 250, 3)).toList();
    var dense = ids.stream().map(id -> new NeighborMapper.Profile(id, 1, 3, 3, 3)).toList();
    when(mapper.profiles(7L)).thenReturn(sparse).thenReturn(dense);
    var overlap =
        ids.stream()
            .flatMap(id -> REVIEWS.stream().map(r -> new LibraryMapper.Signal(id, r.movieId(), r.stars())))
            .toList();
    when(mapper.ratings(ids, sparse.getLast(), 7L)).thenReturn(overlap);
    when(mapper.ratings(ids, dense.getLast(), null)).thenReturn(overlap);

    neighbors.load(7L);
    verify(mapper).profiles(7L);
    verify(mapper).ratings(ids, sparse.getLast(), 7L);
    verify(mapper).ratings(argThat(winners -> winners.size() == 40), eq(sparse.getLast()), isNull());
    verifyNoMoreInteractions(mapper);
    clearInvocations(mapper);
    neighbors.load(7L);
    verify(mapper).profiles(7L);
    verify(mapper).ratings(ids, dense.getLast(), null);
    verifyNoMoreInteractions(mapper);
  }

  @Test
  void statusUsesOneModelSnapshotWithoutScoringAndRankingPredictsOnlyValidUnratedCandidates() {
    var artifact =
        new AlsModel.Artifact(
            "cinematch.als.v1",
            new AlsModel.Parameters(1, 1, .1, 42),
            new long[] {11, 12, 13, 14, 15, 99},
            new double[][] {{1}, {.4}, {.5}, {.8}, {.9}, {.2}});
    var model = spy(new AlsModel(artifact));
    var mappings = new ArrayList<TrainingData.Mapping>();
    for (long id = 1; id <= 6; id++)
      mappings.add(
          new TrainingData.Mapping(
              id, 10 + id, "电影" + id, id == 5 ? 1999 : 2000, null, "", "test"));
    var registry = mock(ModelRegistry.class);
    when(registry.active()).thenReturn(new ModelRegistry.Loaded("v1", model, mappings));
    var personalizer = new ModelPersonalizer(registry);
    // Movies 1 and 2 are outside the candidate cap. 5 is stale and 6 has no trained vector.
    var candidates = List.of(movie(3), movie(4), movie(5), movie(6));
    var history = List.of(movie(1), movie(2), movie(3));
    var status = personalizer.status(candidates, history, REVIEWS);
    verify(registry).active();
    assertEquals(Map.of("rank", 1, "trainingItems", 6), status.details());
    assertEquals("v1", status.modelVersion());
    assertEquals(4, status.mappedMovies());
    assertEquals(3, status.mappedRatings());
    assertTrue(status.ready());
    verify(model, never()).foldIn(anyMap());
    verify(model, never()).predict(any(), anyLong());

    var ranked = personalizer.context(candidates, history, REVIEWS);
    verify(registry, times(2)).active();
    verify(model).foldIn(anyMap());
    verify(model).predict(any(), anyLong());
    var reference = new AlsModel(artifact).predictions(Map.of(11L, 5.0, 12L, 1.0, 13L, 3.0));
    assertEquals(Map.of(4L, reference.get(14L)), ranked.scores());
    assertEquals(status.engine(), ranked.engine());
    assertEquals(status.version(), ranked.version());
  }

  @Test
  void sparseRankingAppliesOnlyToEligibleBalancedPicksAndKeepsRawPredictions() {
    var registry = mock(ModelRegistry.class);
    var artifact = new AlsModel.Artifact("cinematch.als.v2", new AlsModel.Parameters(1, 1, .1, 42),
        new long[] {11, 12, 13, 14, 15}, new double[][] {{1}, {1}, {1}, {1}, {1}},
        new int[] {5, 5, 5, 1, 100});
    var mappings = LongStream.rangeClosed(1, 5)
        .mapToObj(id -> new TrainingData.Mapping(id, 10 + id, "电影" + id, 2000, null, "", "test"))
        .toList();
    when(registry.active()).thenReturn(new ModelRegistry.Loaded("test", new AlsModel(artifact), mappings));
    var films = LongStream.rangeClosed(1, 6).mapToObj(RecommendationApplicationServiceTest::movie).toList();
    var enabled = new ModelPersonalizer(registry, true);
    var original = new ModelPersonalizer(registry, false).context(films, films, REVIEWS);
    var model = enabled.context(films, films, REVIEWS);
    assertEquals(original.scores(), model.scores());
    assertTrue(original.trainingCounts().isEmpty());
    assertEquals(Map.of(4L, 1, 5L, 100), model.trainingCounts());
    assertTrue(enabled.status(films, films, REVIEWS).trainingCounts().isEmpty());
    var many = LongStream.rangeClosed(1, 11)
        .mapToObj(id -> new LibraryMapper.Review(id, 4, "")).toList();
    assertTrue(enabled.context(films, films, many).trainingCounts().isEmpty());
    var balanced = RecommendationService.Options.DEFAULT;
    var adjustments = SparseRanking.adjustments(model, balanced, SparseRanking.WEIGHT);
    assertEquals(-.09, adjustments.get(4L), 1e-9);
    assertEquals(.09, adjustments.get(5L), 1e-9);
    for (var option : List.of(new RecommendationService.Options(true, Set.of(), 0, Set.of()),
        new RecommendationService.Options(false, Set.of("剧情"), 0, Set.of()),
        new RecommendationService.Options(false, Set.of(), 90, Set.of())))
      assertTrue(SparseRanking.adjustments(model, option, SparseRanking.WEIGHT).isEmpty());
    var catalog = mock(CatalogCache.class);
    var library = mock(LibraryMapper.class);
    var profiles = mock(ProfileMapper.class);
    var neighbors = mock(NeighborService.class);
    var observations = mock(RecommendationObservation.class);
    when(catalog.candidates()).thenReturn(films);
    when(library.preferenceMovies(7L)).thenReturn(films.subList(0, 3));
    when(profiles.preferences(7L)).thenReturn(new ProfileMapper.Preferences("", true));
    when(neighbors.load(7L)).thenReturn(new NeighborService.Evidence(REVIEWS, Map.of()));
    var service = new RecommendationApplicationService(catalog, library, profiles, neighbors,
        mock(FeedbackMapper.class), enabled, new RecommendationService(), observations,
        new RankingPolicy("", "", false));
    var result = service.recommend(7L, balanced);
    assertEquals(5L, result.picks().getFirst().movie().id());
    verify(observations).record(7L, "balanced", 3, result.picks(), "als-sparse-v2:test", null);
    var explore = service.recommend(7L, new RecommendationService.Options(true, Set.of(), 0, Set.of()));
    verify(observations).record(7L, "explore", 3, explore.picks(), "als-v1:test", null);
  }

  @Test
  void observationDetailsUseOneInsertAndPreserveRankingOrder() {
    var jdbc = mock(JdbcTemplate.class);
    var observations = new RecommendationObservation(jdbc);
    var picks =
        List.of(
            new RecommendationService.Pick(movie(4), "", false),
            new RecommendationService.Pick(movie(1), "", true));
    var run = observations.record(7L, "explore", 2, picks);
    assertNotNull(run);
    verify(jdbc)
        .update(
            startsWith("INSERT INTO recommendation_observations"),
            eq(run), eq(4L), eq(1), eq(run), eq(1L), eq(2));
  }
}
