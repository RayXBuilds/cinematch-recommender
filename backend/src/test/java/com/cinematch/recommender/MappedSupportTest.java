package com.cinematch.recommender;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.recommender.ModelRegistry.MappedSupport;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class MappedSupportTest {
  private static final AlsModel.Parameters PARAMETERS = new AlsModel.Parameters(1, 1, .1, 42);

  private static TrainingData.Mapping mapping(long item) {
    return new TrainingData.Mapping(100 + item, item, "电影" + item, 2000, null, "", "fixture");
  }

  @Test
  void usesExternalIdsAndExcludesUnmappedAndMissingItemsFromBucketsAndMedian() {
    var artifact = new AlsModel.Artifact("cinematch.als.v2", PARAMETERS,
        new long[] {1, 2, 3, 4, 5, 6, 7, 8, 9}, new double[9][1],
        new int[] {10, 20, 4, 5, 1, 9, 19, 100_000, 3});
    var mappings = LongStream.rangeClosed(1, 8).mapToObj(MappedSupportTest::mapping).toList();
    assertEquals(new MappedSupport(2, 2, 2, 2, 9.5),
        MappedSupport.from(artifact, mappings).orElseThrow());
    assertEquals(new MappedSupport(1, 0, 1, 1, 10),
        MappedSupport.from(artifact, List.of(mapping(3), mapping(1), mapping(2), mapping(999)))
            .orElseThrow());
    assertTrue(MappedSupport.from(artifact, List.of(mapping(100))).isEmpty());
  }

  @Test
  void localRatingsContributeToTheFinalSupportAndLegacyArtifactsHaveNoCounts() {
    var ratings = LongStream.rangeClosed(1, 5)
        .mapToObj(u -> new AlsModel.Rating(u == 5 ? -1 : u, 7, 4, 0)).toList();
    var artifact = AlsModel.train(ratings, PARAMETERS, ignored -> {});
    var mappings = List.of(mapping(7));
    assertEquals(new MappedSupport(0, 1, 0, 0, 5),
        MappedSupport.from(artifact, mappings).orElseThrow());
    var legacy = new AlsModel.Artifact("cinematch.als.v1", PARAMETERS, artifact.itemIds(),
        artifact.factors());
    assertTrue(MappedSupport.from(legacy, mappings).isEmpty());
    assertTrue(MappedSupport.from(artifact, List.of()).isEmpty());
  }
}
