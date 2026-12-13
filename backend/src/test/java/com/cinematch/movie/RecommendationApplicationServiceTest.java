package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.auth.ProfileMapper;
import com.cinematch.config.SnapshotReads;
import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.*;
import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

class RecommendationApplicationServiceTest {
  private final SnapshotReads snapshots =
      new SnapshotReads(mock(PlatformTransactionManager.class), "jdbc:h2:mem:unit");

  private static Movie movie(long id) {
    return new Movie(
        id, "电影" + id, "Movie", 2000, "剧情", 90, 8, 100, "导演", "中国", "简介", "/p", "/b",
        false, "demo", null, null, null);
  }

  private static MovieProfile.Saved saved(long id) {
    return new MovieProfile.Saved(id, "电影" + id, 2000, "剧情", "导演", "中国", null);
  }

  private static final List<LibraryMapper.Review> REVIEWS =
      List.of(
          new LibraryMapper.Review(1, 5, ""),
          new LibraryMapper.Review(2, 1, ""),
          new LibraryMapper.Review(3, 3, ""));

  @Test
  void listPositionsSurviveOutOfOrderDelivery() {
    var entries = new ArrayList<Long>();
    for (int position : List.of(3, 1, 4, 2)) {
      RecommendationHistory.putAtPosition(entries, position, 10L * position);
    }
    assertEquals(List.of(10L, 20L, 30L, 40L), List.copyOf(entries));
  }

  @Test
  void inactiveAccountNeedsNoFollowUpReadsAndKeepsItsPreferences() {
    var library = mock(LibraryMapper.class);
    var profiles = mock(ProfileMapper.class);
    var history = mock(RecommendationHistory.class);
    var neighbors = mock(NeighborService.class);
    var reads = mock(SnapshotReads.class);
    var reader = new RecommendationReader(reads, profiles, neighbors, history);
    when(profiles.rankingAccount("viewer"))
        .thenReturn(new ProfileMapper.RankingAccount(7L, "剧情", false, false));
    var inputs = reader.forRanking("viewer");
    assertEquals(7L, inputs.userId());
    assertEquals(new ProfileMapper.Preferences("剧情", false), inputs.preferences());
    assertTrue(inputs.evidence().reviews().isEmpty());
    assertTrue(inputs.entries().isEmpty());
    assertTrue(inputs.history().isEmpty());
    assertTrue(inputs.hidden().isEmpty());
    verifyNoInteractions(reads, library, neighbors, history);
  }

  @Test
  void activeSnapshotRechecksPreferencesEvenWhenHistoryWasJustRemoved() {
    var library = mock(LibraryMapper.class);
    var profiles = mock(ProfileMapper.class);
    var history = mock(RecommendationHistory.class);
    var reader = new RecommendationReader(
        snapshots, profiles, new NeighborService(library, mock(NeighborMapper.class)),
        history);
    when(profiles.rankingAccount("viewer"))
        .thenReturn(new ProfileMapper.RankingAccount(7L, "剧情", true, true));
    var preferences = new ProfileMapper.Preferences("动画", false);
    when(history.read(7L))
        .thenReturn(new RecommendationHistory.State(preferences, List.of(), List.of(), Set.of()))
        .thenReturn(new RecommendationHistory.State(
            preferences, List.of(new LibraryMapper.Entry(4L, "WATCHLIST")), List.of(), Set.of()));
    when(history.movies(7L)).thenReturn(List.of(saved(4)));

    var latest = reader.forRanking("viewer");
    assertTrue(latest.history().isEmpty());
    assertEquals(new ProfileMapper.Preferences("动画", false), latest.preferences());
    verify(library, never()).preferenceMovies(anyLong());
    verify(history, never()).movies(anyLong());
    assertEquals(List.of(saved(4)), reader.forRanking("viewer").history());
    verify(history).movies(7L);
    verify(library, never()).preferenceMovies(anyLong());
    verify(library, never()).ratingSummaries(anyLong());
    verify(library, never()).entries(anyLong());
  }

  @Test
  void onlyLoadsNeighborsOnceThreeRatingsCanContribute() {
    var catalog = mock(CatalogCache.class);
    var library = mock(LibraryMapper.class);
    var profiles = mock(ProfileMapper.class);
    var history = mock(RecommendationHistory.class);
    var neighbors = mock(NeighborMapper.class);
    var registry = mock(ModelRegistry.class);
    var service =
        new RecommendationApplicationService(
            catalog,
            new RecommendationReader(
                snapshots, profiles, new NeighborService(library, neighbors),
                history),
            new ModelPersonalizer(registry),
            new RecommendationService(),
            mock(RecommendationObservation.class), new RankingPolicy("", "", false),
            new ObservationWriteLimiter());
    when(catalog.candidates()).thenReturn(List.of(movie(4)));
    when(profiles.rankingAccount("viewer"))
        .thenReturn(new ProfileMapper.RankingAccount(7L, "", true, true));
    var preferences = new ProfileMapper.Preferences("", true);
    when(history.read(7L))
        .thenReturn(new RecommendationHistory.State(preferences, List.of(), REVIEWS.subList(0, 2), Set.of()))
        .thenReturn(new RecommendationHistory.State(preferences, List.of(), REVIEWS, Set.of()));

    var sparse = service.recommend("viewer", RecommendationService.Options.DEFAULT);
    assertEquals(4L, sparse.picks().getFirst().movie().id());
    verify(neighbors, never()).profiles(anyLong());
    verify(catalog).candidates();
    verify(registry).active();
    service.recommend("viewer", RecommendationService.Options.DEFAULT);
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
  void starterGroupsMatchIndividualSelectionAcrossTiesAndOverlappingGenres() {
    var models = new ModelPersonalizer(mock(ModelRegistry.class));
    var random = new Random(37);
    var combinations = List.of("剧情", "科幻", "剧情,科幻", "喜剧,剧情", "动画", "科幻,剧情");
    for (int size : List.of(0, 1, 9, 12, 18, 80, 500)) {
      var movies = new ArrayList<Movie>();
      for (int i = 1; i <= size; i++) {
        String genres = combinations.get(random.nextInt(combinations.size()));
        movies.add(new Movie(i, "电影" + i, "", 2020, genres, 90, 8, random.nextInt(5),
            "导演", "中国", "", "", "", false, "demo", null, null, null));
      }
      Collections.shuffle(movies, random);
      var excluded = Set.of(2L, 3L, 17L);
      var pool = new ArrayList<>(movies);
      pool.removeIf(m -> excluded.contains(m.id()));
      var expected = new ArrayList<Movie>();
      var counts = new HashMap<String, Integer>();
      while (!pool.isEmpty() && expected.size() < 12) {
        var best = Collections.min(pool, Comparator.<Movie>comparingInt(m ->
            Arrays.stream(m.genres().split(",")).mapToInt(g -> counts.getOrDefault(g, 0)).sum())
            .thenComparing(Comparator.comparingInt(Movie::ratingCount).reversed())
            .thenComparingLong(Movie::id));
        pool.remove(best);
        expected.add(best);
        for (var genre : best.genres().split(",")) counts.merge(genre, 1, Integer::sum);
      }
      assertEquals(expected, models.starters(movies, excluded));
    }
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
    var history = List.of(saved(1), saved(2), saved(3));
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
    assertEquals(List.of(movie(4)), personalizer.starters(candidates, Set.of(3L)));
  }

  @Test
  void freshHistoryIdentityOverridesCachedCandidateEvenWhenContentFeaturesMatch() {
    var model = new AlsModel(new AlsModel.Artifact(
        "cinematch.als.v1", new AlsModel.Parameters(1, 1, .1, 42),
        new long[] {11, 12, 13}, new double[][] {{1}, {.4}, {.5}}));
    var registry = mock(ModelRegistry.class);
    var links = List.of(
        new TrainingData.Mapping(1, 11, "电影1", 2000, null, "", "test"),
        new TrainingData.Mapping(2, 12, "电影2", 2000, "source/2", "", "test"),
        new TrainingData.Mapping(3, 13, "电影3", 2000, "source/3", "", "test"));
    when(registry.active()).thenReturn(new ModelRegistry.Loaded("v1", model, links));
    var candidates = List.of(movie(1), movie(2), movie(3));
    var history = List.of(
        new MovieProfile.Saved(1, "同编号新片", 2000, "剧情", "导演", "中国", null),
        new MovieProfile.Saved(2, "电影2", 2000, "剧情", "导演", "中国", "source/replaced"),
        new MovieProfile.Saved(3, "译名变更", 2000, "剧情", "导演", "中国", "source/3"));
    var shared = new RecommendationFeatures().catalog(candidates).space();
    assertSame(shared, shared.withHistory(history));
    var models = new ModelPersonalizer(registry);
    var status = models.status(candidates, history, REVIEWS);
    assertEquals(1, status.mappedRatings());
    assertEquals(1, status.mappedMovies());
    assertFalse(status.ready());
    assertEquals(status, models.context(candidates, history, REVIEWS));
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
    var history = mock(RecommendationHistory.class);
    var neighbors = mock(NeighborService.class);
    var observations = mock(RecommendationObservation.class);
    when(catalog.candidates()).thenReturn(films);
    when(history.movies(7L)).thenReturn(List.of(saved(1), saved(2), saved(3)));
    when(profiles.rankingAccount("viewer"))
        .thenReturn(new ProfileMapper.RankingAccount(7L, "", true, true));
    when(history.read(7L)).thenReturn(new RecommendationHistory.State(
        new ProfileMapper.Preferences("", true), List.of(), REVIEWS, Set.of()));
    when(neighbors.load(7L, REVIEWS)).thenReturn(new NeighborService.Evidence(REVIEWS, Map.of()));
    var service = new RecommendationApplicationService(
        catalog, new RecommendationReader(
            snapshots, profiles, neighbors, history),
        enabled, new RecommendationService(), observations, new RankingPolicy("", "", false),
        new ObservationWriteLimiter());
    var result = service.recommend("viewer", balanced);
    assertEquals(5L, result.picks().getFirst().movie().id());
    verify(observations).record(7L, "balanced", 3, result.picks(), "als-sparse-v2:test", null);
    var explore = service.recommend("viewer", new RecommendationService.Options(true, Set.of(), 0, Set.of()));
    verify(observations).record(7L, "explore", 3, explore.picks(), "als-v1:test", null);
  }

  @Test
  void observationDetailsUseOneInsertAndPreserveRankingOrder() throws Exception {
    var jdbc = mock(JdbcTemplate.class);
    var row = mock(java.sql.ResultSet.class);
    when(row.getBoolean(1)).thenReturn(true);
    when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Object>>any(), any(Object[].class)))
        .thenAnswer(call -> call.<RowMapper<?>>getArgument(1).mapRow(row, 0));
    var observations = new RecommendationObservation(jdbc);
    var picks =
        List.of(
            new RecommendationService.Pick(movie(4), "", false),
            new RecommendationService.Pick(movie(1), "", true));
    var run = observations.record(7L, "explore", 2, picks);
    assertNotNull(run);
    verify(jdbc, never()).update(startsWith("DELETE"), any(Object[].class));
    verify(jdbc)
        .update(
            startsWith("INSERT INTO recommendation_observations"),
            eq(run), eq(4L), eq(1), eq(run), eq(1L), eq(2));
  }
}
