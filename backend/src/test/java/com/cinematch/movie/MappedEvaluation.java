package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.catalog.CatalogImportService;
import com.cinematch.library.LibraryMapper;
import com.cinematch.recommender.*;
import com.cinematch.recommender.AlsModel.Rating;
import com.cinematch.recommender.TrainingData.Mapping;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Shared input checks, time ordering and ranking metrics for optional MovieLens experiments. */
abstract class MappedEvaluation {
  static final Path BUNDLE = Path.of("../data/catalog/movies.json");
  static final int[] LENGTHS = {3, 5, 10};
  static final Path OUTPUT = Path.of("target");
  final JsonMapper json = JsonMapper.builder().build();
  final RecommendationService ranker = new RecommendationService();

  record Panel(Map<Long, List<Rating>> history, Map<Long, Set<Long>> relevant) {}

  record Result(
      int ratings, double ndcg, double recall, double precision, double headShare, int distinct) {}

  static final class Sample {
    final Set<Long> films = new HashSet<>();
    final List<Double> ndcg = new ArrayList<>();
    double recall;
    int hits, head;

    void add(List<Long> picks, Set<Long> relevant, Set<Long> popular) {
      films.addAll(picks);
      int found = 0;
      double dcg = 0, ideal = 0;
      for (int i = 0; i < picks.size(); i++) {
        double gain = 1 / Math.log(i + 2);
        if (i < relevant.size()) ideal += gain;
        long id = picks.get(i);
        if (popular.contains(id)) head++;
        if (relevant.contains(id)) {
          dcg += gain;
          found++;
        }
      }
      ndcg.add(dcg / ideal);
      hits += found;
      recall += found / (double) relevant.size();
    }

    Result summarize(int length) {
      int n = ndcg.size();
      return new Result(length, ndcg.stream().mapToDouble(x -> x).average().orElseThrow(),
          recall / n, hits / (12.0 * n), head / (12.0 * n), films.size());
    }
  }

  static Panel panel(
      List<Rating> ordered, Map<Long, TrainingData.Mapping> links, long cutoff, long end,
      Set<Long> excludedUsers) {
    Map<Long, List<Rating>> history = new TreeMap<>();
    Map<Long, Set<Long>> relevant = new TreeMap<>();
    for (var r : ordered) {
      if (r.time() > end) break;
      var link = links.get(r.item());
      if (link == null || excludedUsers.contains(r.user())) continue;
      if (r.time() <= cutoff) history.computeIfAbsent(r.user(), id -> new ArrayList<>()).add(r);
      else if (r.value() >= 4) relevant.computeIfAbsent(r.user(), id -> new HashSet<>()).add(link.movieId());
    }
    relevant.keySet().removeIf(u -> history.getOrDefault(u, List.of()).size() < 10);
    return new Panel(history, relevant);
  }

  record Split(long cutoff, Panel panel, List<Rating> train, Map<Long, Mapping> links) {}

  static Split split(Dataset data, boolean small, boolean validationPhase) {
    var all = data.ratings();
    long first = all.get((int) (all.size() * .7) - 1).time();
    if (!small) {
      // Keep the previous MovieLens 1M test cohort and exclusions intact.
      long second = all.get((int) (all.size() * .8) - 1).time();
      var validation = panel(all, data.links(), first, second, Set.of());
      var target = validationPhase ? validation : panel(all, data.links(), second, Long.MAX_VALUE, validation.relevant().keySet());
      long cutoff = validationPhase ? first : second;
      var train = all.stream()
          .filter(r -> r.time() <= cutoff && !target.relevant().containsKey(r.user())).toList();
      return new Split(cutoff, target, train, data.links());
    }
    // Most latest-small users rate movies in one session. Hold out users arriving after training.
    long cutoff = validationPhase ? all.get(all.size() / 2 - 1).time() : first;
    long end = validationPhase ? first : Long.MAX_VALUE;
    var train = all.stream().filter(r -> r.time() <= cutoff).toList();
    var trainUsers = new HashSet<Long>();
    var links = new TreeMap<Long, Mapping>();
    for (var r : train) {
      trainUsers.add(r.user());
      if (data.links().containsKey(r.item())) links.put(r.item(), data.links().get(r.item()));
    }
    Map<Long, List<Rating>> history = new TreeMap<>();
    Map<Long, Set<Long>> relevant = new TreeMap<>();
    for (var r : all) {
      if (r.time() > end) break;
      if (trainUsers.contains(r.user()) || !links.containsKey(r.item())) continue;
      var prior = history.computeIfAbsent(r.user(), id -> new ArrayList<>());
      // Do not split a simultaneous batch across the history and the relevance window.
      if (prior.size() < 10 || r.time() == prior.getLast().time()) prior.add(r);
      else if (r.value() >= 4)
        relevant.computeIfAbsent(r.user(), id -> new HashSet<>()).add(links.get(r.item()).movieId());
    }
    return new Split(cutoff, new Panel(history, relevant), train, links);
  }

  static Map<Long, Movie> index(List<Movie> movies) {
    var result = new HashMap<Long, Movie>();
    for (Movie m : movies) assertNull(result.put(m.id(), m));
    return result;
  }

  List<Movie> catalog(Collection<TrainingData.Mapping> mappings, List<Rating> train) throws Exception {
    var metadata = new HashMap<String, CatalogImportService.Entry>();
    for (var entry : json.readValue(BUNDLE.toFile(), CatalogImportService.Entry[].class))
      assertNull(metadata.put(entry.sourceUrl(), entry));
    var stats = new HashMap<Long, DoubleSummaryStatistics>();
    for (var row : train)
      stats.computeIfAbsent(row.item(), id -> new DoubleSummaryStatistics()).accept(row.value());
    var movies = new ArrayList<Movie>();
    for (var mapping : mappings) {
      var input = metadata.get(mapping.sourceUrl()).movie();
      assertEquals(mapping.title(), input.title());
      assertEquals(mapping.releaseYear(), input.releaseYear());
      var counts = stats.get(mapping.itemId());
      assertNotNull(counts);
      // Use static metadata only. Never inject the catalog's later ratings or popularity.
      movies.add(new Movie(mapping.movieId(), input.title(), input.originalTitle(), input.releaseYear(),
          input.genres(), input.runtime(), 2 * counts.getAverage(), (int) counts.getCount(),
          input.director(), input.country(), "", "", "", false, "douban", null, mapping.sourceUrl(), null));
    }
    movies.sort(Comparator.comparingInt(Movie::ratingCount).reversed().thenComparingLong(Movie::id));
    return List.copyOf(movies);
  }

  List<Movie> fullCatalog(Collection<TrainingData.Mapping> mappings) throws Exception {
    var mappedIds = new HashMap<String, Long>();
    for (var link : mappings) mappedIds.put(link.sourceUrl(), link.movieId());
    // Unmapped titles receive stable local IDs outside the mapped range.
    long next = Collections.max(mappedIds.values()) + 1;
    var movies = new ArrayList<Movie>();
    for (var entry : json.readValue(BUNDLE.toFile(), CatalogImportService.Entry[].class)) {
      Long id = mappedIds.get(entry.sourceUrl());
      movies.add(entry.movie().movie(id == null ? next++ : id));
    }
    movies.sort(Comparator.comparingInt(Movie::ratingCount).reversed().thenComparingLong(Movie::id));
    return List.copyOf(movies);
  }

  List<Long> rank(List<Movie> movies, List<Movie> known, List<LibraryMapper.Review> reviews,
      RecommendationService.Options options, ModelPersonalizer.Context model, double weight) {
    return rank(movies, known, reviews, options, model, weight, false);
  }

  List<Long> rank(List<Movie> movies, List<Movie> known, List<LibraryMapper.Review> reviews,
      RecommendationService.Options options, ModelPersonalizer.Context model, double weight, boolean tail) {
    return rank(movies, known, reviews, options, new RecommendationService.Scores(Map.of(),
        model.scores(), ModelPersonalizer.MODEL_WEIGHT, SparseRanking.adjustments(model, options, weight), tail));
  }

  List<Long> rank(List<Movie> movies, List<Movie> known, List<LibraryMapper.Review> reviews,
      RecommendationService.Options options, RecommendationService.Scores scores) {
    var picks = ranker.rankWithScores(movies, known, List.of(), reviews, List.of(), Set.of(), options, scores);
    var ranked = picks.stream().map(p -> p.movie().id()).toList();
    assertEquals(12, ranked.size());
    assertEquals(12, new HashSet<>(ranked).size());
    assertTrue(Collections.disjoint(ranked, options.skipped()));
    return ranked;
  }

  private static String digest(Path file) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
  }

  private static List<Rating> read(Path csv) throws Exception {
    var all = new ArrayList<Rating>();
    try (var reader = Files.newBufferedReader(csv)) {
      assertEquals("userId,movieId,rating,timestamp", reader.readLine());
      String line;
      while ((line = reader.readLine()) != null) {
        String[] v = line.split(",");
        all.add(new Rating(Long.parseLong(v[0]), Long.parseLong(v[1]),
            Double.parseDouble(v[2]), Long.parseLong(v[3])));
      }
    }
    all.sort(Comparator.comparingLong(Rating::time)
        .thenComparingLong(Rating::user).thenComparingLong(Rating::item));
    return all;
  }

  static Sample[] samples() {
    return new Sample[] {new Sample(), new Sample(), new Sample()};
  }

  static List<Double> pairedInterval(Sample[] base, Sample[] variant) {
    // Each person contributes three correlated rankings, so resample people, not individual lists.
    double[] diff = new double[base[0].ndcg.size()];
    for (int i = 0; i < diff.length; i++)
      for (int j = 0; j < base.length; j++)
        diff[i] += (variant[j].ndcg.get(i) - base[j].ndcg.get(i)) / base.length;
    var random = new Random(20261213);
    var estimates = new double[2000];
    for (int i = 0; i < estimates.length; i++) {
      for (int j = 0; j < diff.length; j++) estimates[i] += diff[random.nextInt(diff.length)];
      estimates[i] /= diff.length;
    }
    Arrays.sort(estimates);
    return List.of(estimates[49], estimates[1949]);
  }

  record Dataset(List<Rating> ratings, Map<Long, TrainingData.Mapping> links,
                 Set<Long> ids, Map<String, String> hashes) {}

  Dataset load(Path dir) throws Exception {
    var manifest = json.readTree(dir.resolve("manifest.json").toFile());
    Path csv = dir.resolve("ratings.csv"), mappingFile = dir.resolve("mappings.json");
    Map<String, String> hashes = Map.of("ratings", digest(csv), "mappings", digest(mappingFile),
        "catalog", digest(BUNDLE));
    if (manifest.path("sourceSha256").has("catalog"))
      assertEquals(manifest.path("sourceSha256").path("catalog").asText(), hashes.get("catalog"));
    assertEquals(manifest.path("sha256").path("ratings.csv").asText(), hashes.get("ratings"));
    assertEquals(manifest.path("sha256").path("mappings.json").asText(), hashes.get("mappings"));
    Map<Long, TrainingData.Mapping> links = new TreeMap<>();
    var ids = new HashSet<Long>();
    for (var link : json.readValue(mappingFile.toFile(), TrainingData.Mapping[].class)) {
      assertNull(links.put(link.itemId(), link));
      assertTrue(ids.add(link.movieId()));
    }
    var all = read(csv);
    assertEquals(manifest.path("ratings").asInt(), all.size());
    assertEquals(manifest.path("mappedItems").asInt(), links.size());
    return new Dataset(all, links, ids, new TreeMap<>(hashes));
  }

  ModelPersonalizer trainModel(List<Rating> train, Collection<TrainingData.Mapping> mappings) {
    var als = new AlsModel(AlsModel.train(train, AlsModel.Parameters.defaults(), i -> {}));
    var registry = mock(ModelRegistry.class);
    when(registry.active()).thenReturn(new ModelRegistry.Loaded("offline", als, List.copyOf(mappings)));
    return new ModelPersonalizer(registry);
  }
}
