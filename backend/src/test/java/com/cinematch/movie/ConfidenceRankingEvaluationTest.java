package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cinematch.library.LibraryMapper.Review;
import com.cinematch.recommender.ModelPersonalizer;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Select on earlier latest-small users only. Report later users and dense 1M separately. */
class ConfidenceRankingEvaluationTest extends MappedEvaluation {
  private enum Policy {
    BASE, QUARTER, HALF, ADAPTIVE, LIGHT, LIGHT_ADAPTIVE;
    double strength(int ratings) {
      return switch (this) {
        case BASE -> 0;
        case QUARTER -> .25;
        case HALF -> .50;
        case ADAPTIVE -> .5 * Math.sqrt(3.0 / ratings);
        case LIGHT -> .10;
        case LIGHT_ADAPTIVE -> .10 * Math.sqrt(3.0 / ratings);
      };
    }
  }

  private record Row(Result metrics, int fewReturned, int fewHits, int changedLists,
      int fullDistinct, int fullFewReturned, int fullChangedLists) {}

  private static final class Group {
    final Sample[] samples = samples();
    final List<Row> rows = new ArrayList<>();
    double meanNdcg() {
      return rows.stream().mapToDouble(row -> row.metrics().ndcg()).average().orElseThrow();
    }
    int fewHits() {
      return rows.stream().mapToInt(Row::fewHits).sum();
    }
    boolean acceptable(Group base) {
      if (fewHits() < base.fewHits() * .9) return false;
      for (int i = 0; i < LENGTHS.length; i++) {
        var old = base.rows.get(i).metrics();
        var current = rows.get(i).metrics();
        if (current.ndcg() < old.ndcg() - .005 || current.recall() < old.recall() - .005
            || rows.get(i).fullDistinct() < .95 * base.rows.get(i).fullDistinct()
            || current.distinct() < .95 * old.distinct()
            || current.headShare() > old.headShare() + .03) return false;
      }
      return true;
    }
  }

  private static final class Counts {
    final Set<Long> full = new HashSet<>();
    int fewReturned, fewHits, changed, fullFew, fullChanged;

    void record(List<Long> picks, List<Long> baseline, List<Long> entire, List<Long> fullBaseline,
        Set<Long> few, Set<Long> relevant) {
      if (!picks.equals(baseline)) changed++;
      if (!entire.equals(fullBaseline)) fullChanged++;
      full.addAll(entire);
      for (long id : picks) {
        if (!few.contains(id)) continue;
        fewReturned++;
        if (relevant.contains(id)) fewHits++;
      }
      for (long id : entire) if (few.contains(id)) fullFew++;
    }
  }

  private static final Path VALIDATION = OUTPUT.resolve("confidence-validation.json");

  @Test
  void compareConfidence() throws Exception {
    String source = System.getProperty("confidence.evaluation.data", "");
    assumeTrue(!source.isBlank(), "Optional MovieLens confidence comparison");
    String phase = System.getProperty("confidence.evaluation.phase", "validation");
    assertTrue(Set.of("validation", "test", "dense").contains(phase));
    boolean validate = phase.equals("validation");
    boolean dense = phase.equals("dense");
    var data = load(Path.of(source));
    assertEquals(dense ? 1_000_209 : 100_836, data.ratings().size());
    var split = split(data, !dense, validate);
    var users = split.panel().relevant().keySet();
    assertTrue(users.size() >= 30);
    var links = split.links();
    var movies = catalog(links.values(), split.train());
    var full = fullCatalog(data.links().values());
    var mapped = index(movies);
    var entire = index(full);
    var popular = new HashSet<Long>();
    movies.stream().limit(movies.size() / 5).forEach(m -> popular.add(m.id()));
    var few = new HashSet<Long>();
    movies.stream().filter(m -> m.ratingCount() <= 4).forEach(m -> few.add(m.id()));
    var policies = EnumSet.of(Policy.BASE);
    Policy selected = Policy.BASE;
    if (validate) {
      policies = EnumSet.allOf(Policy.class);
    } else {
      var frozen = json.readTree(VALIDATION.toFile());
      assertEquals("validation", frozen.path("phase").asText());
      if (!dense) assertEquals(data.hashes(), json.treeToValue(frozen.get("hashes"), Map.class));
      selected = Policy.valueOf(frozen.path("selected").asText());
      assertEquals(Policy.LIGHT_ADAPTIVE, selected, "Revalidate the deployed policy before testing");
      policies.add(selected);
    }
    var groups = new EnumMap<Policy, Group>(Policy.class);
    policies.forEach(p -> groups.put(p, new Group()));
    var personalizer = trainModel(split.train(), links.values());
    for (int i = 0; i < LENGTHS.length; i++) {
      int length = LENGTHS[i];
      var counts = new EnumMap<Policy, Counts>(Policy.class);
      policies.forEach(p -> counts.put(p, new Counts()));
      for (long user : users) {
        var history = split.panel().history().get(user);
        var relevant = split.panel().relevant().get(user);
        var seen = new HashSet<Long>();
        history.forEach(r -> assertTrue(seen.add(links.get(r.item()).movieId())));
        assertTrue(Collections.disjoint(relevant, seen));
        var reviews = history.subList(history.size() - length, history.size()).stream()
            .map(r -> new Review(links.get(r.item()).movieId(), (int) Math.round(r.value()), "")).toList();
        var known = reviews.stream().map(r -> mapped.get(r.movieId())).toList();
        var fullKnown = reviews.stream().map(r -> entire.get(r.movieId())).toList();
        var context = personalizer.context(movies, known, reviews);
        assertEquals(length, context.mappedRatings());
        var options = new RecommendationService.Options(false, Set.of(), 0, seen);
        List<Long> original = null, originalFull = null;
        for (var policy : policies) {
          var fusion = SparseRanking.fuse(context, options, policy.strength(length));
          if (policy == Policy.LIGHT_ADAPTIVE) assertEquals(fusion, SparseRanking.fuse(context, options, true));
          var scores = new RecommendationService.Scores(Map.of(), fusion.predictions(),
              ModelPersonalizer.MODEL_WEIGHT, fusion.adjustments(), false);
          var picks = rank(movies, known, reviews, options, scores);
          var catalogPicks = rank(full, fullKnown, reviews, options, scores);
          if (policy == Policy.BASE) {
            original = picks;
            originalFull = catalogPicks;
          }
          if (dense) {
            assertEquals(original, picks);
            assertEquals(originalFull, catalogPicks);
          }
          groups.get(policy).samples[i].add(picks, relevant, popular);
          counts.get(policy).record(picks, original, catalogPicks, originalFull, few, relevant);
        }
      }
      for (var p : policies) {
        var g = groups.get(p);
        var c = counts.get(p);
        g.rows.add(new Row(g.samples[i].summarize(length), c.fewReturned, c.fewHits, c.changed,
            c.full.size(), c.fullFew, c.fullChanged));
      }
    }
    var base = groups.get(Policy.BASE);
    var report = new LinkedHashMap<String, Object>();
    report.put("phase", phase);
    report.put("hashes", data.hashes());
    report.put("users", users.size());
    report.put("trainRows", split.train().size());
    report.put("cutoff", split.cutoff());
    report.put("mapped", movies.size());
    report.put("oneToFour", few.size());
    report.put("fullCatalog", full.size());
    for (var policy : policies) {
      var g = groups.get(policy);
      if (validate && g.acceptable(base) && g.meanNdcg() > groups.get(selected).meanNdcg())
        selected = policy;
      report.put(policy.name(), new TreeMap<>(Map.of("rows", g.rows,
          "meanNdcg", g.meanNdcg(), "passes", g.acceptable(base))));
    }
    report.put("selected", selected);
    report.put("pairedNdcgDelta95", pairedInterval(base.samples, groups.get(selected).samples));
    json.writerWithDefaultPrettyPrinter()
        .writeValue(OUTPUT.resolve("confidence-" + phase + ".json").toFile(), report);
  }
}
