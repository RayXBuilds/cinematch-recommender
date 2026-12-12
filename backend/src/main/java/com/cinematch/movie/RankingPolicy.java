package com.cinematch.movie;

import com.cinematch.recommender.ModelPersonalizer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.IntSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Optional user-level split. No assignment table or client-provided bucket is needed. */
@Component
final class RankingPolicy {
  static final double TAIL_BONUS = .03;
  private final String id;
  private final boolean confidenceExperiment;
  private final boolean confidenceRanking;

  RankingPolicy(
      @Value("${app.recommender.tail-experiment:}") String tailId,
      @Value("${app.recommender.confidence-experiment:}") String confidenceId,
      @Value("${app.recommender.confidence-ranking:false}") boolean confidenceRanking) {
    this.confidenceExperiment = !confidenceId.isEmpty();
    this.confidenceRanking = confidenceRanking;
    if (confidenceExperiment && (!tailId.isEmpty() || confidenceRanking))
      throw new IllegalArgumentException("样本加权实验不能与长尾实验或全量样本加权同时启用");
    id = confidenceExperiment ? confidenceId : tailId;
    if (!id.isEmpty() && !id.matches("[a-z0-9][a-z0-9-]{0,31}"))
      throw new IllegalArgumentException("实验编号须为 1–32 位小写字母、数字或短横线，首位不能为短横线");
  }

  record Decision(SparseRanking.Fusion fusion, RecommendationObservation.Experiment experiment,
                  String version, boolean boostTail) {}

  Decision decide(long user, int ratings, boolean tracking, RecommendationService.Options options,
      ModelPersonalizer.Context model, IntSupplier headThreshold) {
    // Both arms must qualify before assignment, regardless of which movies end up in the Top 12.
    boolean enroll = tracking && eligible(ratings, options)
        && (!confidenceExperiment || SparseRanking.hasLowSupport(model));
    var experiment = enroll ? assign(user, headThreshold.getAsInt()) : null;
    boolean treatment = enroll && experiment.arm().equals("treatment");
    var fusion = SparseRanking.fuse(model, options, confidenceRanking || (confidenceExperiment && treatment));
    String version = confidenceExperiment && enroll
        ? "als-confidence-ab:" + model.modelVersion() : fusion.version();
    return new Decision(fusion, experiment, version, treatment && !confidenceExperiment);
  }

  boolean eligible(int ratings, RecommendationService.Options options) {
    return !id.isEmpty() && ratings >= 3 && options.equals(RecommendationService.Options.DEFAULT);
  }

  RecommendationObservation.Experiment assign(long user, int headThreshold) {
    // Only the experiment and the account affect the split, including across instances/restarts.
    var bucket = UUID.nameUUIDFromBytes((id + "/" + user).getBytes(StandardCharsets.UTF_8));
    return new RecommendationObservation.Experiment(
        id, (bucket.getLeastSignificantBits() & 1) == 0 ? "control" : "treatment", headThreshold);
  }

  static boolean isTail(Movie movie, int headThreshold) {
    return movie.ratingCount() >= 20 && movie.ratingCount() < headThreshold && movie.rating() >= 7;
  }
}
