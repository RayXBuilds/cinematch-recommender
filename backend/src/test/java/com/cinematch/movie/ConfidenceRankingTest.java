package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.recommender.ModelPersonalizer;
import java.util.*;
import org.junit.jupiter.api.Test;

class ConfidenceRankingTest {
  private static final RecommendationService.Options DEFAULT = RecommendationService.Options.DEFAULT;
  private static final Map<Long, Double> RAW =
      Map.of(1L, 5., 2L, 3., 3L, 2., 4L, 5., 5L, 5.);
  private static final Map<Long, Integer> COUNTS =
      Map.of(1L, 1, 2L, 2, 3L, 1, 4L, 19, 5L, 20);

  private ModelPersonalizer.Context model(int ratings, Map<Long, Integer> counts) {
    return new ModelPersonalizer.Context("fixture", ratings, 10, Map.of(), RAW, counts);
  }

  @Test
  void supportWeightIsBoundedAndTapersWithBothKindsOfEvidence() {
    var context = model(3, COUNTS);
    var original = SparseRanking.fuse(context, DEFAULT, false);
    var adjusted = SparseRanking.fuse(context, DEFAULT, true);
    assertEquals("als-sparse-v2:fixture", original.version());
    assertEquals("als-confidence-v3:fixture", adjusted.version());
    assertSame(RAW, original.predictions());
    assertEquals(original.adjustments(), adjusted.adjustments());
    assertEquals(4.81, adjusted.predictions().get(1L), 1e-12);
    assertEquals(4.99, adjusted.predictions().get(4L), 1e-12);
    assertEquals(5., RAW.get(1L));
    for (long id : List.of(2L, 3L, 5L)) assertEquals(RAW.get(id), adjusted.predictions().get(id));
    var more = SparseRanking.fuse(model(10, COUNTS), DEFAULT, true);
    assertEquals(5 - .19 * Math.sqrt(.3), more.predictions().get(1L), 1e-12);
    assertThrows(IllegalArgumentException.class, () -> SparseRanking.fuse(context, DEFAULT, Double.NaN));
  }

  @Test
  void oldModelsDenseItemsInactiveAndFilteredRequestsPreserveTheBaseline() {
    for (var context : List.of(ModelPersonalizer.Context.NONE, model(2, COUNTS),
        model(3, Map.of()), model(3, Map.of(1L, 20, 2L, 400)))) {
      assertEquals(SparseRanking.fuse(context, DEFAULT, false),
          SparseRanking.fuse(context, DEFAULT, true));
    }
    var model = model(3, COUNTS);
    for (var option : List.of(new RecommendationService.Options(true, Set.of(), 0, Set.of()),
        new RecommendationService.Options(false, Set.of("剧情"), 0, Set.of()),
        new RecommendationService.Options(false, Set.of(), 90, Set.of())))
      assertEquals(SparseRanking.fuse(model, option, false), SparseRanking.fuse(model, option, true));
  }

  @Test
  void bothArmsShareAComparisonKeyAndOnlyTreatmentChangesThePrediction() {
    var policy = new RankingPolicy("", "pilot", false);
    var model = model(3, COUNTS);
    var arms = new HashSet<String>();
    for (long id = 1; id <= 100; id++) {
      var decision = policy.decide(id, 3, true, DEFAULT, model, () -> 123);
      assertEquals("als-confidence-ab:fixture", decision.version());
      assertFalse(decision.boostTail());
      assertEquals("pilot", decision.experiment().id());
      String arm = decision.experiment().arm();
      arms.add(arm);
      assertEquals(SparseRanking.fuse(model, DEFAULT, arm.equals("treatment")), decision.fusion());
    }
    assertEquals(Set.of("control", "treatment"), arms);
    var skipped = new RecommendationService.Options(false, Set.of(), 0, Set.of(1L));
    for (var decision : List.of(
        policy.decide(1, 3, false, DEFAULT, model, () -> fail("opt-out")),
        policy.decide(1, 3, true, skipped, model, () -> fail("next page")),
        policy.decide(1, 3, true, DEFAULT, model(3, Map.of(1L, 30)), () -> fail("dense")))) {
      assertNull(decision.experiment());
      assertSame(RAW, decision.fusion().predictions());
      assertEquals(decision.fusion().version(), decision.version());
    }
    var rollout = new RankingPolicy("", "", true)
        .decide(1, 3, false, DEFAULT, model, () -> fail("rollout"));
    assertEquals("als-confidence-v3:fixture", rollout.version());
    assertNull(rollout.experiment());
    assertThrows(IllegalArgumentException.class, () -> new RankingPolicy("tail", "pilot", false));
    assertThrows(IllegalArgumentException.class, () -> new RankingPolicy("", "pilot", true));
  }
}
