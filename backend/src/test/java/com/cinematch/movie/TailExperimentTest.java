package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.auth.ProfileMapper;
import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.ModelPersonalizer;
import com.cinematch.recommender.ModelRegistry;
import java.util.*;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class TailExperimentTest {
  private static final RecommendationService.Options DEFAULT = RecommendationService.Options.DEFAULT;
  private final RankingPolicy experiment = new RankingPolicy("tail-01", "", false);
  private final RecommendationService ranker = new RecommendationService();

  @Test
  void assignmentIsStablePerAccountAndRestrictedToUnfilteredFirstPages() {
    assertThrows(IllegalArgumentException.class, () -> new RankingPolicy("test/1", "", false));
    assertThrows(IllegalArgumentException.class, () -> new RankingPolicy("a".repeat(33), "", false));
    assertFalse(new RankingPolicy("", "", false).eligible(3, DEFAULT));
    assertFalse(experiment.eligible(2, DEFAULT));
    assertTrue(experiment.eligible(3, DEFAULT));
    for (var options : List.of(
        new RecommendationService.Options(true, Set.of(), 0, Set.of()),
        new RecommendationService.Options(false, Set.of("剧情"), 0, Set.of()),
        new RecommendationService.Options(false, Set.of(), 120, Set.of()),
        new RecommendationService.Options(false, Set.of(), 0, Set.of(1L)))) {
      assertFalse(experiment.eligible(3, options));
    }
    var restarted = new RankingPolicy("tail-01", "", false);
    int treatment = 0;
    for (long id = 1; id <= 1000; id++) {
      String arm = experiment.assign(id, 100).arm();
      assertEquals(arm, restarted.assign(id, 999).arm());
      if (arm.equals("treatment")) treatment++;
    }
    assertTrue(treatment > 400 && treatment < 600);
  }

  private static Movie movie(long id, int votes, double rating) {
    return new Movie(id, "影片" + id, "Movie", 2000, "剧情", 120, rating, votes,
        "导演" + id, "中国", "", "", "", false, "demo", null, null, null);
  }

  private static List<Movie> pool() {
    return LongStream.rangeClosed(1, 13)
        .mapToObj(id -> movie(id, id == 13 ? 20 : 1000, 7.5)).toList();
  }

  private List<RecommendationService.Pick> rank(boolean boost, double gap) {
    var scores = new RecommendationService.Scores(
        Map.of(13L, -gap / .65), Map.of(), .45, Map.of(), boost);
    return ranker.rankWithScores(
        pool(), List.of(), List.of(), List.of(), List.of(), Set.of(), DEFAULT, scores);
  }

  @Test
  void onlyLastPositionCanChangeAndNeverAcrossTheScoreLimit() {
    assertTrue(RankingPolicy.isTail(movie(1, 20, 7), 100));
    assertFalse(RankingPolicy.isTail(movie(1, 19, 8), 100));
    assertFalse(RankingPolicy.isTail(movie(1, 100, 8), 100));
    assertFalse(RankingPolicy.isTail(movie(1, 99, 6.9), 100));
    var control = rank(false, .029);
    var treatment = rank(true, .029);
    assertEquals(control.subList(0, 11), treatment.subList(0, 11));
    assertEquals(12, control.getLast().movie().id());
    assertEquals(13, treatment.getLast().movie().id());
    assertEquals(control, rank(true, .031));
    assertFalse(treatment.getLast().exploration());
  }

  @Test
  void theArmRecordedMatchesTheRankingAndPausedUsersGetTheOriginalOrder() {
    var catalog = mock(CatalogCache.class);
    var reader = mock(RecommendationReader.class);
    var observations = mock(RecommendationObservation.class);
    var service = new RecommendationApplicationService(
        catalog, reader,
        new ModelPersonalizer(mock(ModelRegistry.class)), ranker, observations, experiment,
        new ObservationWriteLimiter());
    when(catalog.candidates()).thenReturn(pool());
    var history = LongStream.rangeClosed(21, 23)
        .mapToObj(id -> new LibraryMapper.Review(id, 4, "")).toList();
    for (String arm : List.of("treatment", "control")) {
      long user = LongStream.rangeClosed(1, 100)
          .filter(id -> experiment.assign(id, 1000).arm().equals(arm)).findFirst().orElseThrow();
      var evidence = new NeighborService.Evidence(history, Map.of());
      when(reader.forRanking("user" + user))
          .thenReturn(new RecommendationReader.Inputs(
              user, evidence, List.of(), List.of(), new ProfileMapper.Preferences("", true), Set.of()))
          .thenReturn(new RecommendationReader.Inputs(
              user, evidence, List.of(), List.of(), new ProfileMapper.Preferences("", false), Set.of()));
      var result = service.page("user" + user, DEFAULT);
      assertEquals(arm.equals("control") ? 12 : 13, result.picks().getLast().movie().id());
      verify(observations).record(user, "balanced", 3, result.picks(),
          RecommendationObservation.VERSION, experiment.assign(user, 1000));
      var paused = service.page("user" + user, DEFAULT);
      assertEquals(12, paused.picks().getLast().movie().id());
      assertNull(paused.requestId());
      verify(observations, times(1)).record(eq(user), anyString(), anyInt(), anyList(), anyString(), any());
    }
  }
}
