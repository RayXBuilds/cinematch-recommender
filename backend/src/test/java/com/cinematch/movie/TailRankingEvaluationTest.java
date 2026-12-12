package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cinematch.library.LibraryMapper;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Fixed last-slot intervention. Never select parameters using these results. */
class TailRankingEvaluationTest extends MappedEvaluation {
  private record Distribution(int lists, int changed, int eligibleMovies, int countBefore,
      int countAfter, int distinctBefore, int distinctAfter) {}

  private static final class Comparison {
    final Set<Long> eligible = new HashSet<>();
    final Set<Long> before = new HashSet<>(), after = new HashSet<>();
    int lists, changed, countBefore, countAfter;

    Comparison(List<Movie> catalog, int threshold) {
      for (Movie movie : catalog)
        if (RankingPolicy.isTail(movie, threshold)) eligible.add(movie.id());
    }

    void add(List<Long> a, List<Long> b) {
      assertEquals(a.subList(0, 11), b.subList(0, 11));
      if (!a.equals(b)) {
        assertFalse(eligible.contains(a.getLast()));
        assertTrue(eligible.contains(b.getLast()));
        changed++;
      }
      lists++;
      before.addAll(a);
      after.addAll(b);
      for (long id : a) if (eligible.contains(id)) countBefore++;
      for (long id : b) if (eligible.contains(id)) countAfter++;
    }

    Distribution summary() {
      assertEquals(changed, countAfter - countBefore);
      return new Distribution(lists, changed, eligible.size(), countBefore, countAfter,
          before.size(), after.size());
    }
  }

  @Test
  void compareAtFixedMargin() throws Exception {
    String source = System.getProperty("tail.evaluation.data", "");
    assumeTrue(!source.isBlank(), "Optional MovieLens last-slot comparison");
    var data = load(Path.of(source));
    boolean small = data.ratings().size() == 100_836;
    assertTrue(small || data.ratings().size() == 1_000_209);
    var split = split(data, small, false);
    var users = split.panel().relevant().keySet();
    assertTrue(users.size() >= 30);
    var links = split.links();
    var movies = catalog(links.values(), split.train());
    var full = fullCatalog(data.links().values());
    var mapped = index(movies);
    var entire = index(full);
    var model = trainModel(split.train(), links.values());
    var popular = new HashSet<Long>();
    movies.stream().limit(movies.size() / 5).forEach(m -> popular.add(m.id()));
    Sample[] control = samples(), treatment = samples();
    var rows = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < LENGTHS.length; i++) {
      int length = LENGTHS[i];
      var subset = new Comparison(movies, ranker.headThreshold(movies));
      var catalog = new Comparison(full, ranker.headThreshold(full));
      for (long user : users) {
        var history = split.panel().history().get(user);
        var relevant = split.panel().relevant().get(user);
        var seen = new HashSet<Long>();
        history.forEach(r -> assertTrue(seen.add(links.get(r.item()).movieId())));
        assertTrue(Collections.disjoint(relevant, seen));
        var reviews = history.subList(history.size() - length, history.size()).stream()
            .map(r -> new LibraryMapper.Review(links.get(r.item()).movieId(),
                (int) Math.round(r.value()), "")).toList();
        var known = reviews.stream().map(r -> mapped.get(r.movieId())).toList();
        var context = model.context(movies, known, reviews);
        assertEquals(length, context.mappedRatings());
        // Use skipped IDs solely to exclude previously consumed movies in the offline replay.
        var options = new RecommendationService.Options(false, Set.of(), 0, seen);
        var a = rank(movies, known, reviews, options, context, SparseRanking.WEIGHT, false);
        var b = rank(movies, known, reviews, options, context, SparseRanking.WEIGHT, true);
        control[i].add(a, relevant, popular);
        treatment[i].add(b, relevant, popular);
        subset.add(a, b);
        // The full catalog has unlabelled titles. Keep its later ratings out of accuracy metrics.
        var fullKnown = reviews.stream().map(r -> entire.get(r.movieId())).toList();
        catalog.add(rank(full, fullKnown, reviews, options, context, SparseRanking.WEIGHT, false),
            rank(full, fullKnown, reviews, options, context, SparseRanking.WEIGHT, true));
      }
      var row = new LinkedHashMap<String, Object>();
      row.put("control", control[i].summarize(length));
      row.put("treatment", treatment[i].summarize(length));
      row.put("mapped", subset.summary());
      row.put("fullCatalog", catalog.summary());
      rows.add(row);
    }
    var report = new LinkedHashMap<String, Object>();
    report.put("hashes", data.hashes());
    report.put("cutoff", split.cutoff());
    report.put("trainRows", split.train().size());
    report.put("users", users.size());
    report.put("mappedMovies", data.links().size());
    report.put("trainedMappings", links.size());
    report.put("catalogSize", full.size());
    report.put("bonus", RankingPolicy.TAIL_BONUS);
    report.put("groups", rows);
    report.put("pairedNdcgDelta95", pairedInterval(control, treatment));
    var output = OUTPUT.resolve(small ? "tail-small.json" : "tail-1m.json");
    json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
  }
}
