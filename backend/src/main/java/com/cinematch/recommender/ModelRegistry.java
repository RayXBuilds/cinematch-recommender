package com.cinematch.recommender;

import com.cinematch.movie.*;
import jakarta.annotation.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ModelRegistry implements ApplicationRunner {
  public record Version(
      String id,
      String dataset,
      String status,
      int iteration,
      AlsModel.Parameters parameters,
      Map<String, Object> summary,
      String error,
      String createdAt,
      String completedAt,
      boolean active) {}

  public record Loaded(String id, AlsModel model, List<TrainingData.Mapping> mappings) {}

  /** Support at training time, including site ratings appended to the external data. */
  record MappedSupport(
      int oneToFour, int fiveToNine, int tenToNineteen, int twentyPlus, double median) {
    static Optional<MappedSupport> from(
        AlsModel.Artifact artifact, List<TrainingData.Mapping> mappings) {
      if (artifact.ratingCounts() == null || mappings.isEmpty()) return Optional.empty();
      Set<Long> mapped = new HashSet<>();
      mappings.forEach(m -> mapped.add(m.itemId()));
      int[] counts = new int[mapped.size()];
      int size = 0, low = 0, medium = 0, high = 0;
      for (int i = 0; i < artifact.itemIds().length; i++) {
        if (!mapped.contains(artifact.itemIds()[i])) continue;
        int count = artifact.ratingCounts()[i];
        counts[size++] = count;
        if (count < 5) low++;
        else if (count < 10) medium++;
        else if (count < 20) high++;
      }
      if (size == 0) return Optional.empty();
      Arrays.sort(counts, 0, size);
      double median = (counts[(size - 1) / 2] + counts[size / 2]) / 2.0;
      return Optional.of(new MappedSupport(low, medium, high, size - low - medium - high, median));
    }
  }

  private static final Logger log = LoggerFactory.getLogger(ModelRegistry.class);
  private final JdbcTemplate jdbc;
  private final TrainingData data;
  private final TransactionTemplate transactions;
  private final ExecutorService worker =
      Executors.newSingleThreadExecutor(Thread.ofPlatform().name("als-training").factory());
  private final ScheduledExecutorService timer =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("als-heartbeat").factory());
  private final AtomicReference<String> training = new AtomicReference<>();
  private final TrainingLease lease;
  private final JsonMapper json = JsonMapper.builder().build();
  private volatile Loaded cached;
  private final String startupDataset;
  private final boolean startupActivate;

  public ModelRegistry(
      JdbcTemplate jdbc,
      TrainingData data,
      TransactionTemplate transactions,
      @Value("${app.recommender.train:}") String startupDataset,
      @Value("${app.recommender.activate:false}") boolean startupActivate) {
    this.jdbc = jdbc;
    this.data = data;
    this.transactions = transactions;
    this.lease = new TrainingLease(jdbc, transactions);
    this.startupDataset = startupDataset;
    this.startupActivate = startupActivate;
  }

  @PostConstruct
  void recover() {
    lease.recover();
    timer.scheduleWithFixedDelay(
        this::heartbeat, TrainingLease.HEARTBEAT_SECONDS, TrainingLease.HEARTBEAT_SECONDS,
        TimeUnit.SECONDS);
  }

  void heartbeat() {
    try {
      lease.heartbeat(training.get());
    } catch (RuntimeException e) {
      // A temporary database failure must not cancel all future renewals.
      log.warn("Cannot refresh recommendation training lease", e);
    }
  }

  @PreDestroy
  void stop() {
    timer.shutdownNow();
    worker.shutdownNow();
    String id = training.get();
    if (id != null) fail(id, "应用关闭中断了训练，请重新创建任务");
  }

  @Override
  public void run(ApplicationArguments ignored) {
    if (startupDataset.isBlank()) return;
    try {
      start(startupDataset, AlsModel.Parameters.defaults(), startupActivate);
    } catch (TrainingLease.Busy e) {
      log.info("Skipping startup training of {} because another run is in progress", startupDataset);
    }
  }

  public List<TrainingData.Dataset> datasets() {
    return data.datasets();
  }

  public List<Version> list() {
    String active = activeId();
    return jdbc.query(
        "SELECT"
            + " id,dataset,status,iteration,parameters_json,summary_json,error_message,created_at,completed_at"
            + " FROM recommendation_models ORDER BY created_at DESC,id DESC",
        (r, n) -> {
          var summary = r.getString("summary_json");
          @SuppressWarnings("unchecked")
          Map<String, Object> details =
              summary == null ? Map.of() : json.readValue(summary, Map.class);
          return new Version(
              r.getString("id"),
              r.getString("dataset"),
              r.getString("status"),
              r.getInt("iteration"),
              json.readValue(r.getString("parameters_json"), AlsModel.Parameters.class),
              details,
              r.getString("error_message"),
              r.getTimestamp("created_at").toInstant().toString(),
              r.getTimestamp("completed_at") == null
                  ? null
                  : r.getTimestamp("completed_at").toInstant().toString(),
              Objects.equals(active, r.getString("id")));
        });
  }

  public String start(String dataset, AlsModel.Parameters parameters, boolean activate) {
    if (!data.datasets().stream().anyMatch(d -> d.name().equals(dataset) && d.available()))
      throw bad("数据集尚未准备好");
    String id = UUID.randomUUID().toString();
    if (!training.compareAndSet(null, id)) throw new TrainingLease.Busy();
    try {
      lease.reserve(id, dataset, json.writeValueAsString(parameters));
    } catch (RuntimeException e) {
      training.set(null);
      throw e;
    }
    try {
      worker.execute(() -> train(id, dataset, parameters, activate));
    } catch (RuntimeException e) {
      fail(id, "训练线程不可用，请重新创建任务");
      training.set(null);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "训练服务暂时不可用", e);
    }
    return id;
  }

  private void train(String id, String dataset, AlsModel.Parameters parameters, boolean activate) {
    try {
      lease.begin(id);
      var input = data.load(dataset, id);
      long start = System.nanoTime();
      var artifact =
          AlsModel.train(input.ratings(), parameters, iteration -> lease.progress(id, iteration));
      Map<String, Object> summary = new LinkedHashMap<>(input.summary());
      summary.put("trainingMillis", (System.nanoTime() - start) / 1_000_000);
      MappedSupport.from(artifact, input.mappings())
          .ifPresent(support -> summary.put("mappedSupport", support));
      summary.put("algorithm", "explicit-als-wr");
      summary.put("evaluated", false);
      summary.put("trainedAt", Instant.now().toString());
      String details = json.writeValueAsString(summary);
      String weights = json.writeValueAsString(artifact);
      String mappings = json.writeValueAsString(input.mappings());
      // Publish the artifact and optional pointer together, after fencing out expired workers.
      transactions.executeWithoutResult(
          tx -> {
            lease.lockRegistry();
            lease.complete(id, details, weights, mappings);
            if (activate) activateLocked(id);
          });
      if (activate) cached = null;
    } catch (Exception e) {
      fail(id, e instanceof IllegalArgumentException && e.getMessage() != null
          ? e.getMessage() : "训练未完成，请检查服务器日志与数据文件");
      log.warn("Recommendation training {} failed", id, e);
    } finally {
      training.set(null);
    }
  }

  private void fail(String id, String message) {
    try {
      lease.fail(id, message);
    } catch (RuntimeException e) {
      log.warn("Cannot record failure of training {}, awaiting lease expiry", id, e);
    }
  }

  public String activeId() {
    return jdbc.queryForObject(
        "SELECT active_model_id FROM recommendation_model_state WHERE id=1", String.class);
  }

  private Loaded load(String id) {
    var rows =
        jdbc.query(
            "SELECT artifact_json,mappings_json FROM recommendation_models WHERE id=? AND"
                + " status='READY'",
            (r, n) ->
                new Loaded(
                    id,
                    new AlsModel(json.readValue(r.getString(1), AlsModel.Artifact.class)),
                    List.of(json.readValue(r.getString(2), TrainingData.Mapping[].class))),
            id);
    if (rows.isEmpty()) throw bad("该版本尚未训练完成或不存在");
    return rows.getFirst();
  }

  public Loaded active() {
    String id = activeId();
    if (id == null) return null;
    Loaded snapshot = cached;
    if (snapshot != null && snapshot.id().equals(id)) return snapshot;
    return loadActive(id);
  }

  // Serialize only artifact loading. A concurrent switch cannot change a caller's local snapshot.
  private synchronized Loaded loadActive(String id) {
    Loaded snapshot = cached;
    if (snapshot != null && snapshot.id().equals(id)) return snapshot;
    try {
      snapshot = load(id);
      cached = snapshot;
      return snapshot;
    } catch (RuntimeException e) {
      log.error("Active recommendation model {} cannot load; using hybrid fallback", id, e);
      return null;
    }
  }

  public void activate(String id) {
    transactions.executeWithoutResult(
        status -> {
          lease.lockRegistry();
          activateLocked(id);
        });
    cached = null;
  }

  private void activateLocked(String id) {
    var loaded = load(id);
    // Stop once the minimum coverage is proven. Do not load the catalog under the state lock.
    Set<Long> valid = new HashSet<>();
    var mappings = loaded.mappings();
    for (int start = 0; start < mappings.size() && valid.size() < 3; start += 128) {
      var batch = new HashMap<Long, TrainingData.Mapping>();
      for (var m : mappings.subList(start, Math.min(start + 128, mappings.size())))
        if (loaded.model().contains(m.itemId())) batch.put(m.movieId(), m);
      if (batch.isEmpty()) continue;
      String slots = String.join(",", Collections.nCopies(batch.size(), "?"));
      var movies = jdbc.query(
          "SELECT * FROM movies WHERE id IN (" + slots + ")",
          (r, n) -> MovieRows.read(r), batch.keySet().toArray());
      for (var movie : movies)
        if (batch.get(movie.id()).matches(movie)) valid.add(movie.id());
    }
    if (valid.size() < 3) throw bad("有效电影映射不足，不能启用该模型");
    jdbc.update("UPDATE recommendation_model_state SET active_model_id=? WHERE id=1", id);
  }

  public void disable() {
    transactions.executeWithoutResult(
        s -> {
          lease.lockRegistry();
          jdbc.update("UPDATE recommendation_model_state SET active_model_id=NULL WHERE id=1");
        });
    cached = null;
  }

  public void delete(String id) {
    transactions.executeWithoutResult(
        s -> {
          lease.lockRegistry();
          if (id.equals(activeId())) throw conflict("请先切换或停用当前模型");
          var states =
              jdbc.queryForList(
                  "SELECT status FROM recommendation_models WHERE id=?", String.class, id);
          if (states.stream().anyMatch(x -> Set.of("QUEUED", "RUNNING").contains(x)))
            throw conflict("训练中的任务不能删除");
          jdbc.update("DELETE FROM recommendation_models WHERE id=?", id);
        });
  }

  public Map<String, Object> export(String id) {
    var model = load(id);
    return Map.of(
        "format",
        "cinematch.model-export.v1",
        "id",
        id,
        "artifact",
        model.model().artifact(),
        "mappings",
        model.mappings(),
        "version",
        list().stream().filter(v -> v.id().equals(id)).findFirst().orElseThrow());
  }

  private static ResponseStatusException bad(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }
}
