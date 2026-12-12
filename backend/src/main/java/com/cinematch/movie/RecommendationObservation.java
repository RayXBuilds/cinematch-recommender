package com.cinematch.movie;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Observational, authenticated first-party feedback. Never treats a returned card as viewed. */
@Service
public class RecommendationObservation {
  public static final String VERSION = "hybrid-v2.1";
  private final JdbcTemplate jdbc;

  public RecommendationObservation(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Experiment(String id, String arm, int headThreshold) {
    public Experiment {
      if (id == null || id.isBlank() || id.length() > 32
          || !("control".equals(arm) || "treatment".equals(arm)))
        throw new IllegalArgumentException("推荐实验编号或分组无效");
    }
  }

  public record Metrics(
      String version,
      String mode,
      String segment,
      long users,
      long requests,
      long served,
      long exposed,
      long clicked,
      long saved,
      long rated,
      long highlyRated,
      Double clickRate,
      Double saveRate,
      Double ratingRate,
      long dismissed,
      Double dismissRate,
      long lowRated,
      Double highRatingShare,
      String experimentId,
      String experimentArm,
      Long tailExposed,
      Double tailShare,
      long distinctExposed) {}

  public boolean enabled(long user) {
    return tracking(user, false);
  }

  private boolean tracking(long user, boolean lockProfile) {
    return jdbc
        .query(
            "SELECT recommendation_tracking FROM user_profiles WHERE user_id=?"
                + (lockProfile ? " FOR UPDATE" : ""),
            (r, n) -> r.getBoolean(1),
            user)
        .stream()
        .findFirst()
        .orElse(true);
  }

  @Transactional
  public void setting(long user, boolean enabled) {
    jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user);
    jdbc.update(
        "INSERT INTO user_profiles(user_id,recommendation_tracking) VALUES(?,?) ON DUPLICATE KEY"
            + " UPDATE recommendation_tracking=?",
        user,
        enabled,
        enabled);
  }

  @Transactional
  public void clear(long user) {
    jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user);
    jdbc.update("DELETE FROM recommendation_runs WHERE user_id=?", user);
  }

  @Transactional
  public String record(
      long user, String mode, int ratings, List<RecommendationService.Pick> picks) {
    return record(user, mode, ratings, picks, VERSION);
  }

  @Transactional
  public String record(
      long user, String mode, int ratings, List<RecommendationService.Pick> picks, String version) {
    return record(user, mode, ratings, picks, version, null);
  }

  @Transactional
  public String record(
      long user,
      String mode,
      int ratings,
      List<RecommendationService.Pick> picks,
      String version,
      Experiment experiment) {
    if (picks.isEmpty()) return null;
    // Serialize per-user retention and opt-out with ordinary application transactions.
    jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user);
    if (!enabled(user)) return null;
    String id = UUID.randomUUID().toString();
    String segment = ratings == 0 ? "new" : ratings < 20 ? "sparse" : "active";
    if (experiment == null) {
      jdbc.update(
          "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment)"
              + " VALUES(?,?,?,?,?)",
          id, user, version, mode, segment);
    } else {
      jdbc.update(
          "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,"
              + "experiment_id,experiment_arm) VALUES(?,?,?,?,?,?,?)",
          id, user, version, mode, segment, experiment.id(), experiment.arm());
    }
    // Keep all positions in the same transaction and release the per-user lock sooner.
    insertPicks(id, picks, experiment);
    jdbc.update(
        "DELETE FROM recommendation_runs WHERE user_id=? AND created_at<?",
        user,
        Timestamp.from(Instant.now().minus(Duration.ofDays(90))));
    var old =
        jdbc.queryForList(
            "SELECT id FROM recommendation_runs WHERE user_id=? AND id<>? ORDER BY created_at"
                + " DESC,id DESC LIMIT 1000 OFFSET 199",
            String.class,
            user,
            id);
    old.forEach(run -> jdbc.update("DELETE FROM recommendation_runs WHERE id=?", run));
    return id;
  }

  private void insertPicks(String id, List<RecommendationService.Pick> picks, Experiment experiment) {
    String columns = experiment == null ? "run_id,movie_id,position" : "run_id,movie_id,position,long_tail";
    String row = experiment == null ? "(?,?,?)" : "(?,?,?,?)";
    var values = new ArrayList<Object>((experiment == null ? 3 : 4) * picks.size());
    for (int i = 0; i < picks.size(); i++) {
      var movie = picks.get(i).movie();
      values.add(id);
      values.add(movie.id());
      values.add(i + 1);
      // Use the same catalog snapshot and threshold that the ranker saw.
      if (experiment != null) values.add(RankingPolicy.isTail(movie, experiment.headThreshold()));
    }
    jdbc.update(
        "INSERT INTO recommendation_observations(" + columns + ") VALUES "
            + String.join(",", Collections.nCopies(picks.size(), row)),
        values.toArray());
  }

  @Transactional
  public void event(long user, String run, long movie, String event) {
    observe(user, run, movie, event.equals("click") ? Action.CLICK : Action.EXPOSURE);
  }

  // Only the server-side hide operation may report a dismissal. No run ID means no attribution.
  @Transactional
  public void dismiss(long user, String run, long movie) {
    if (run != null && run.length() == 36) observe(user, run, movie, Action.DISMISS);
  }

  private enum Action { EXPOSURE, CLICK, DISMISS }

  private record Previous(
      boolean enabled, String run, Timestamp created, boolean clicked, boolean dismissed, long nextExposure) {}

  // The row for a disabled user is distinct from a missing card. Only a new exposure needs a
  // sequence number. Its aggregate covers one movie in the user's retained runs (at most 200).
  private static final String PREVIOUS = """
      SELECT COALESCE(p.recommendation_tracking,TRUE), o.run_id, r.created_at,
             o.clicked_at IS NOT NULL, o.dismissed_at IS NOT NULL,
             CASE WHEN COALESCE(p.recommendation_tracking,TRUE)
                       AND o.run_id IS NOT NULL AND o.exposed_at IS NULL
                  THEN (SELECT COALESCE(MAX(prev.exposure_order),0)+1
                          FROM recommendation_runs prev_run
                          JOIN recommendation_observations prev ON prev.run_id=prev_run.id
                         WHERE prev_run.user_id=u.id AND prev.movie_id=o.movie_id)
                  ELSE 0 END
        FROM users u
        LEFT JOIN user_profiles p ON p.user_id=u.id
        LEFT JOIN recommendation_runs r ON r.user_id=u.id AND r.id=?
        LEFT JOIN recommendation_observations o ON o.run_id=r.id AND o.movie_id=?
       WHERE u.id=?
      """;

  private void observe(long user, String run, long movie, Action action) {
    // Acquire the user's lock before the snapshot read. Opt-out and clear use the same lock.
    jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user);
    var previous = jdbc.queryForObject(
        PREVIOUS,
        (r, n) -> new Previous(r.getBoolean(1), r.getString(2), r.getTimestamp(3), r.getBoolean(4),
            r.getBoolean(5), r.getLong(6)), run, movie, user);
    if (!previous.enabled()) return;
    if (!run.equals(previous.run())) {
      if (action == Action.DISMISS) return;
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "推荐记录不存在");
    }
    if (action == Action.DISMISS && previous.created().before(attributionCutoff())) return;
    boolean recorded = switch (action) {
      case EXPOSURE -> previous.nextExposure() == 0;
      case CLICK -> previous.clicked();
      case DISMISS -> previous.dismissed();
    };
    if (recorded) return;
    var assignments = new ArrayList<String>();
    var args = new ArrayList<Object>();
    if (previous.nextExposure() > 0) {
      assignments.add("exposure_order=?,exposed_at=CURRENT_TIMESTAMP");
      args.add(previous.nextExposure());
    }
    if (action == Action.CLICK) assignments.add("clicked_at=CURRENT_TIMESTAMP");
    if (action == Action.DISMISS) assignments.add("dismissed_at=CURRENT_TIMESTAMP");
    args.add(run);
    args.add(movie);
    jdbc.update(
        "UPDATE recommendation_observations SET " + String.join(",", assignments)
            + " WHERE run_id=? AND movie_id=?", args.toArray());
  }

  private static Timestamp attributionCutoff() {
    return Timestamp.from(Instant.now().minus(Duration.ofDays(7)));
  }

  private static final String LATEST_EXPOSURE =
      "o.exposed_at DESC,o.exposure_order DESC,r.created_at DESC,o.run_id DESC";

  /** The most recent exposure is selected independently for each movie in a batch save. */
  public void attributeSaved(long user, Collection<Long> movies) {
    // Library writes already reference users through foreign keys. Lock just the setting here.
    if (movies.isEmpty() || !tracking(user, true)) return;
    var params = new ArrayList<Object>();
    params.add(user);
    params.add(attributionCutoff());
    params.addAll(movies);
    record Exposure(String runId, long movieId) {}
    var latest =
        jdbc.query(
            "SELECT run_id, movie_id FROM (SELECT o.run_id, o.movie_id,"
                + " ROW_NUMBER() OVER (PARTITION BY o.movie_id ORDER BY " + LATEST_EXPOSURE
                + ") AS seq FROM recommendation_observations o"
                + " JOIN recommendation_runs r ON r.id=o.run_id"
                + " WHERE r.user_id=? AND o.exposed_at>=? AND o.movie_id IN ("
                + String.join(",", Collections.nCopies(movies.size(), "?"))
                + ")) ranked WHERE seq=1",
            (r, n) -> new Exposure(r.getString(1), r.getLong(2)),
            params.toArray());
    if (latest.isEmpty()) return;
    var keys = new ArrayList<Object>(latest.size() * 2);
    for (var exposure : latest) {
      keys.add(exposure.runId());
      keys.add(exposure.movieId());
    }
    jdbc.update(
        "UPDATE recommendation_observations SET saved_at=COALESCE(saved_at,CURRENT_TIMESTAMP)"
            + " WHERE (run_id, movie_id) IN ("
            + String.join(",", Collections.nCopies(latest.size(), "(?,?)"))
            + ")",
        keys.toArray());
  }

  public void attribute(long user, long movie, String action, Integer stars) {
    if (!tracking(user, true)) return;
    var runs =
        jdbc.queryForList(
            "SELECT o.run_id FROM recommendation_observations o JOIN recommendation_runs r ON"
                + " r.id=o.run_id WHERE r.user_id=? AND o.movie_id=? AND o.exposed_at>=? ORDER BY"
                + " " + LATEST_EXPOSURE + " LIMIT 1",
            String.class,
            user,
            movie,
            attributionCutoff());
    if (runs.isEmpty()) return;
    if (action.equals("saved"))
      jdbc.update(
          "UPDATE recommendation_observations SET saved_at=COALESCE(saved_at,CURRENT_TIMESTAMP)"
              + " WHERE run_id=? AND movie_id=?",
          runs.getFirst(),
          movie);
    else
      jdbc.update(
          "UPDATE recommendation_observations SET"
              + " rated_at=COALESCE(rated_at,CURRENT_TIMESTAMP),rating_stars=? WHERE run_id=? AND"
              + " movie_id=?",
          stars,
          runs.getFirst(),
          movie);
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 86400000, initialDelay = 60000)
  public void prune() {
    jdbc.update(
        "DELETE FROM recommendation_runs WHERE created_at<?",
        Timestamp.from(Instant.now().minus(Duration.ofDays(90))));
  }

  public List<Metrics> metrics(int days) {
    return jdbc.query(
        """
        SELECT r.algorithm_version, r.mode, r.segment, r.experiment_id, r.experiment_arm,
               COUNT(DISTINCT r.user_id) AS users, COUNT(DISTINCT r.id) AS requests,
               COUNT(*) AS served, COUNT(o.exposed_at) AS exposed, COUNT(o.clicked_at) AS clicked,
               COUNT(o.saved_at) AS saved, COUNT(o.rated_at) AS rated, COUNT(o.dismissed_at) AS dismissed,
               COUNT(CASE WHEN o.rating_stars >= 4 THEN 1 END) AS highly_rated,
               COUNT(CASE WHEN o.rating_stars BETWEEN 1 AND 2 THEN 1 END) AS low_rated,
               COUNT(CASE WHEN o.long_tail AND o.exposed_at IS NOT NULL THEN 1 END) AS tail_exposed,
               COUNT(DISTINCT CASE WHEN o.exposed_at IS NOT NULL THEN o.movie_id END) AS distinct_exposed
          FROM recommendation_runs r JOIN recommendation_observations o ON r.id = o.run_id
         WHERE r.created_at >= ?
         GROUP BY r.algorithm_version, r.mode, r.segment, r.experiment_id, r.experiment_arm
         ORDER BY r.algorithm_version, r.mode, r.segment, r.experiment_id, r.experiment_arm
        """,
        (r, n) -> {
          String experiment = r.getString("experiment_id");
          Long tail = experiment == null ? null : r.getLong("tail_exposed");
          long exposed = r.getLong("exposed"),
              clicked = r.getLong("clicked"),
              saved = r.getLong("saved"),
              rated = r.getLong("rated"),
              high = r.getLong("highly_rated"),
              dismissed = r.getLong("dismissed");
          return new Metrics(
              r.getString("algorithm_version"),
              r.getString("mode"),
              r.getString("segment"),
              r.getLong("users"),
              r.getLong("requests"),
              r.getLong("served"),
              exposed,
              clicked,
              saved,
              rated,
              high,
              exposed == 0 ? null : clicked / (double) exposed,
              exposed == 0 ? null : saved / (double) exposed,
              exposed == 0 ? null : rated / (double) exposed,
              dismissed,
              exposed == 0 ? null : dismissed / (double) exposed,
              r.getLong("low_rated"),
              rated == 0 ? null : high / (double) rated,
              experiment,
              r.getString("experiment_arm"),
              tail,
              tail == null || exposed == 0 ? null : tail / (double) exposed,
              r.getLong("distinct_exposed"));
        },
        Timestamp.from(Instant.now().minus(Duration.ofDays(days))));
  }
}
