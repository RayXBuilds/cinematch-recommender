package com.cinematch.movie;

import com.cinematch.auth.CurrentAccount;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Observational, authenticated first-party feedback. Never treats a returned card as viewed. */
@Service
public class RecommendationObservation {
  public static final String VERSION = "hybrid-v2.1";
  private final JdbcTemplate jdbc;
  private final ObservationEvents events;

  public RecommendationObservation(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    this.events = new ObservationEvents(jdbc);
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

  private void lockUser(long user) {
    jdbc.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE", Long.class, user);
  }

  public boolean enabled(String username) {
    return jdbc.query(
        "SELECT COALESCE(p.recommendation_tracking,TRUE) FROM users u"
            + " LEFT JOIN user_profiles p ON p.user_id=u.id WHERE u.username=?",
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          return rows.getBoolean(1);
        }, username);
  }

  private boolean trackingForUpdate(long user) {
    return jdbc.query(
        "SELECT recommendation_tracking FROM user_profiles WHERE user_id=? FOR UPDATE",
        rows -> { return !rows.next() || rows.getBoolean(1); }, user);
  }

  @Transactional
  public void setting(String username, boolean enabled) {
    long user = CurrentAccount.lockId(jdbc, username);
    jdbc.update(
        "INSERT INTO user_profiles(user_id,recommendation_tracking) VALUES(?,?) ON DUPLICATE KEY"
            + " UPDATE recommendation_tracking=?",
        user,
        enabled,
        enabled);
  }

  @Transactional
  public void clear(String username) {
    long user = CurrentAccount.lockId(jdbc, username);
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
    // Prepare only request-local data before taking the user lock. No reads here:
    // the consent/retention snapshot must start after the lock on MySQL repeatable read.
    String id = UUID.randomUUID().toString();
    String segment = ratings == 0 ? "new" : ratings < 20 ? "sparse" : "active";
    var cards = prepareCards(id, picks, experiment);
    lockUser(user);
    if (!ObservationRetention.reserve(jdbc, user)) return null;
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
    jdbc.update(cards.sql(), cards.values());
    return id;
  }

  private record Cards(String sql, Object[] values) {}

  private static Cards prepareCards(
      String id, List<RecommendationService.Pick> picks, Experiment experiment) {
    String columns = experiment == null ? "run_id,movie_id,position" : "run_id,movie_id,position,long_tail";
    String row = experiment == null ? "(?,?,?)" : "(?,?,?,?)";
    var values = new Object[(experiment == null ? 3 : 4) * picks.size()];
    int index = 0;
    for (int i = 0; i < picks.size(); i++) {
      var movie = picks.get(i).movie();
      values[index++] = id;
      values[index++] = movie.id();
      values[index++] = i + 1;
      // Use the same catalog snapshot and threshold that the ranker saw.
      if (experiment != null) values[index++] = RankingPolicy.isTail(movie, experiment.headThreshold());
    }
    return new Cards(
        "INSERT INTO recommendation_observations(" + columns + ") VALUES "
            + String.join(",", Collections.nCopies(picks.size(), row)),
        values);
  }

  @Transactional
  public void event(String username, String run, long movie, String event) {
    events.event(CurrentAccount.lockId(jdbc, username), run, movie, event);
  }

  @Transactional
  public void expose(String username, String run, List<Long> movies) {
    events.expose(CurrentAccount.lockId(jdbc, username), run, movies);
  }

  // Only the server-side hide operation may report a dismissal. No run ID means no attribution.
  @Transactional
  public void dismiss(long user, String run, long movie) {
    if (run == null || run.length() != 36) return;
    lockUser(user);
    events.dismiss(user, run, movie);
  }

  static Timestamp attributionCutoff() {
    return Timestamp.from(Instant.now().minus(Duration.ofDays(7)));
  }

  // Use the (movie_id, exposure_user_id, exposure_order) index while checking
  // ownership against the original recommendation as well.
  private static final String ATTRIBUTION_SOURCE =
      " FROM recommendation_observations o JOIN recommendation_runs r ON r.id=o.run_id"
          + " AND r.user_id=o.exposure_user_id WHERE o.exposure_user_id=? AND o.exposed_at>=?";
  private static final String LATEST_EXPOSURE =
      "o.exposed_at DESC,o.exposure_order DESC,r.created_at DESC,o.run_id DESC";

  /** The most recent exposure is selected independently for each movie in a batch save. */
  public void attributeSaved(long user, Collection<Long> movies) {
    // Library writes already reference users through foreign keys. Lock just the setting here.
    if (movies.isEmpty() || !trackingForUpdate(user)) return;
    var params = new ArrayList<Object>();
    params.add(user);
    params.add(attributionCutoff());
    params.addAll(movies);
    record Exposure(String runId, long movieId) {}
    var latest =
        jdbc.query(
            "SELECT run_id, movie_id FROM (SELECT o.run_id, o.movie_id,"
                + " ROW_NUMBER() OVER (PARTITION BY o.movie_id ORDER BY " + LATEST_EXPOSURE
                + ") AS seq" + ATTRIBUTION_SOURCE + " AND o.movie_id IN ("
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
    if (!trackingForUpdate(user)) return;
    var runs =
        jdbc.queryForList(
            "SELECT o.run_id" + ATTRIBUTION_SOURCE + " AND o.movie_id=? ORDER BY "
                + LATEST_EXPOSURE + " LIMIT 1",
            String.class,
            user,
            attributionCutoff(),
            movie);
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
