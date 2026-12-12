package com.cinematch.movie;

import com.cinematch.recommender.ModelPersonalizer;
import java.util.*;

/** Blend a centered popularity prior and optional support weighting without mutating the model. */
final class SparseRanking {
  static final double WEIGHT = .20;
  static final int FULL_SUPPORT = 20;
  private SparseRanking() {}

  record Fusion(Map<Long, Double> predictions, Map<Long, Double> adjustments, String version) {}

  static boolean hasLowSupport(ModelPersonalizer.Context model) {
    return model.ready()
        && model.trainingCounts().values().stream().anyMatch(n -> n > 0 && n < FULL_SUPPORT);
  }

  static Fusion fuse(
      ModelPersonalizer.Context model, RecommendationService.Options options, boolean confidenceRanking) {
    double strength = confidenceRanking && eligible(model, options)
        ? .10 * Math.sqrt((double) ModelPersonalizer.MINIMUM_RATINGS / model.mappedRatings())
        : 0;
    return fuse(model, options, strength);
  }

  // Use the same effective prediction for ranking and explanations, never mutate the ALS snapshot.
  static Fusion fuse(
      ModelPersonalizer.Context model, RecommendationService.Options options, double strength) {
    if (!(strength >= 0 && strength <= 1)) throw new IllegalArgumentException("Invalid shrinkage");
    var prior = adjustments(model, options, WEIGHT);
    String version = prior.isEmpty() ? model.version() : "als-sparse-v2:" + model.modelVersion();
    var raw = model.scores();
    if (strength == 0 || !eligible(model, options)) return new Fusion(raw, prior, version);
    Map<Long, Double> adjusted = null;
    for (var entry : model.trainingCounts().entrySet()) {
      int count = entry.getValue();
      if (count >= FULL_SUPPORT || count <= 0) continue;
      var score = raw.get(entry.getKey());
      if (score == null || score <= 3) continue;
      if (adjusted == null) adjusted = new HashMap<>(raw);
      double confidence = 1 - strength * (1 - count / (double) FULL_SUPPORT);
      adjusted.put(entry.getKey(), 3 + (score - 3) * confidence);
    }
    return adjusted == null ? new Fusion(raw, prior, version)
        : new Fusion(adjusted, prior, "als-confidence-v3:" + model.modelVersion());
  }

  private static boolean eligible(
      ModelPersonalizer.Context model, RecommendationService.Options options) {
    return model.ready() && !model.trainingCounts().isEmpty() && options.discoverySlots() == 0
        && options.genres().isEmpty() && options.maxRuntime() == 0;
  }

  static Map<Long, Double> adjustments(
      ModelPersonalizer.Context model, RecommendationService.Options options, double weight) {
    var counts = model.trainingCounts();
    if (weight == 0 || counts.size() < 2 || !eligible(model, options))
      return Map.of();
    var range = counts.values().stream().mapToInt(Integer::intValue).summaryStatistics();
    if (range.getMin() == range.getMax()) return Map.of();
    double scale = Math.sqrt(range.getMax());
    double mean = counts.values().stream().mapToDouble(Math::sqrt).average().orElseThrow();
    var result = new HashMap<Long, Double>();
    counts.forEach((id, votes) -> result.put(id, weight * (Math.sqrt(votes) - mean) / scale));
    return result;
  }
}
