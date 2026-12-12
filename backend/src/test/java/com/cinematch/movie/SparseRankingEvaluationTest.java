package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;

/** Optional two-stage experiment on mapped MovieLens ratings, without any site user data. */
class SparseRankingEvaluationTest extends MappedEvaluation {
  // Most titles in the full catalog have no MovieLens labels. Measure list changes only.
  private static final class CatalogComparison {
    final Set<Long> before = new HashSet<>(), after = new HashSet<>();
    int slots, mappedBefore, mappedAfter, overlap;

    void add(List<Long> original, List<Long> changed, Set<Long> mapped) {
      before.addAll(original);
      after.addAll(changed);
      slots += original.size();
      for (long id : original) if (mapped.contains(id)) mappedBefore++;
      for (long id : changed) {
        if (mapped.contains(id)) mappedAfter++;
        if (original.contains(id)) overlap++;
      }
    }

    Map<String, Integer> summary(int ratings) {
      return new TreeMap<>(Map.of("ratings", ratings, "slots", slots, "mappedBefore", mappedBefore,
          "mappedAfter", mappedAfter, "distinctBefore", before.size(),
          "distinctAfter", after.size(), "overlap", overlap));
    }
  }

  private static List<Result> results(Sample[] rows) {
    List<Result> values = new ArrayList<>();
    for (int i = 0; i < rows.length; i++) values.add(rows[i].summarize(LENGTHS[i]));
    return values;
  }

  private static boolean eligible(List<Result> baseline, List<Result> alternative) {
    for (int i = 0; i < baseline.size(); i++) {
      var original = baseline.get(i);
      var changed = alternative.get(i);
      if (changed.ndcg() < original.ndcg() || changed.headShare() > original.headShare() + .10
          || changed.distinct() < original.distinct() * .9) return false;
    }
    return true;
  }

  private static double average(List<Result> rows, ToDoubleFunction<Result> metric) {
    return rows.stream().mapToDouble(metric).average().orElseThrow();
  }

  @Test
  void validateOrTestFrozenWeight() throws Exception {
    String source = System.getProperty("sparse.evaluation.data", "");
    assumeTrue(!source.isBlank(), "Optional mapped MovieLens 1M benchmark");
    Path dir = Path.of(source);
    String phase = System.getProperty("sparse.evaluation.phase", "validation");
    assertTrue(Set.of("validation", "test").contains(phase));
    boolean test = phase.equals("test");
    var data = load(dir);
    var all = data.ratings();
    var links = data.links();
    var ids = data.ids();
    var hashes = data.hashes();
    assertEquals(1_000_209, all.size());
    long first = all.get((int) (all.size() * .7) - 1).time();
    long second = all.get((int) (all.size() * .8) - 1).time();
    var validation = panel(all, links, first, second, Set.of());
    var population = test ? panel(all, links, second, Long.MAX_VALUE,
        validation.relevant().keySet()) : validation;
    var users = population.relevant().keySet();
    assertTrue(users.size() >= 30);
    long cutoff = test ? second : first;
    var train = all.stream().filter(r -> r.time() <= cutoff && !users.contains(r.user())).toList();
    var movies = catalog(links.values(), train);
    List<Movie> full = test ? fullCatalog(links.values()) : List.of();
    Map<Long, Movie> fullById = new HashMap<>();
    full.forEach(m -> fullById.put(m.id(), m));
    var comparisons = new ArrayList<CatalogComparison>();
    for (int length : LENGTHS) comparisons.add(new CatalogComparison());
    Map<Long, Movie> byId = new TreeMap<>();
    movies.forEach(m -> byId.put(m.id(), m));
    var popular = new HashSet<Long>();
    movies.stream().limit(movies.size() / 5).forEach(m -> popular.add(m.id()));
    double selected = 0;
    var weights = new LinkedHashSet<>(List.of(0.0));
    if (test) {
      var frozen = json.readTree(OUTPUT.resolve("sparse-validation.json").toFile());
      assertEquals("validation", frozen.path("phase").asText());
      assertEquals(hashes, json.treeToValue(frozen.get("hashes"), Map.class));
      selected = frozen.get("selectedWeight").asDouble();
      assertEquals(SparseRanking.WEIGHT, selected, "Published weight must match the frozen choice");
      weights.add(selected);
    } else weights.addAll(List.of(.10, .20, .30));
    var personalizer = trainModel(train, links.values());
    Map<Double, Sample[]> groups = new TreeMap<>();
    for (double weight : weights) groups.put(weight, samples());
    var popularity = samples();
    for (long user : users) {
      var history = population.history().get(user);
      var relevant = population.relevant().get(user);
      Set<Long> consumed = new HashSet<>();
      history.forEach(r -> assertTrue(consumed.add(links.get(r.item()).movieId())));
      assertTrue(Collections.disjoint(relevant, consumed));
      var head = movies.stream().map(Movie::id).filter(id -> !consumed.contains(id)).limit(12).toList();
      assertEquals(12, head.size());
      for (int i = 0; i < LENGTHS.length; i++) {
        var reviews = history.subList(history.size() - LENGTHS[i], history.size()).stream()
            .map(r -> new LibraryMapper.Review(links.get(r.item()).movieId(), (int) r.value(), "")).toList();
        var known = reviews.stream().map(r -> byId.get(r.movieId())).toList();
        var model = personalizer.context(movies, known, reviews);
        assertEquals(LENGTHS[i], model.mappedRatings());
        var options = new RecommendationService.Options(false, Set.of(), 0, consumed);
        popularity[i].add(head, relevant, popular);
        for (var entry : groups.entrySet()) {
          var ranked = rank(movies, known, reviews, options, model, entry.getKey());
          entry.getValue()[i].add(ranked, relevant, popular);
        }
        if (test) {
          // Adding unmapped titles changes content features but leaves ALS predictions unchanged.
          var fullHistory = reviews.stream().map(r -> fullById.get(r.movieId())).toList();
          comparisons.get(i).add(rank(full, fullHistory, reviews, options, model, 0),
              rank(full, fullHistory, reviews, options, model, selected), ids);
        }
      }
    }
    var base = results(groups.get(0.0));
    if (!test) {
      double best = average(base, Result::ndcg);
      for (var entry : groups.entrySet()) {
        var outcome = results(entry.getValue());
        double score = average(outcome, Result::ndcg);
        if (eligible(base, outcome) && score > best) {
          selected = entry.getKey();
          best = score;
        }
      }
    }
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("phase", phase);
    report.put("hashes", new TreeMap<>(hashes));
    report.put("cutoff", cutoff);
    report.put("trainRows", train.size());
    report.put("mappedMovies", movies.size());
    report.put("users", users.size());
    report.put("popularity", results(popularity));
    groups.forEach((w, sample) -> report.put("weight_" + w, results(sample)));
    report.put("selectedWeight", selected);
    report.put("passesGuardrails", eligible(base, results(groups.get(selected))));
    report.put("pairedNdcgDelta95", pairedInterval(groups.get(0.0), groups.get(selected)));
    if (test) {
      report.put("catalogSize", full.size());
      var rows = new ArrayList<Map<String, Integer>>();
      for (int i = 0; i < LENGTHS.length; i++) rows.add(comparisons.get(i).summary(LENGTHS[i]));
      report.put("catalogComparison", rows);
    }
    json.writerWithDefaultPrettyPrinter().writeValue(OUTPUT.resolve("sparse-" + phase + ".json").toFile(), report);
  }
}
