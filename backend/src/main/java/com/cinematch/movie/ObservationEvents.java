package com.cinematch.movie;

import java.sql.Timestamp;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Card writes share one ownership and consent check. The caller holds the user lock. */
final class ObservationEvents {
  private final JdbcTemplate jdbc;

  ObservationEvents(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  void event(long user, String run, long movie, String event) {
    observe(user, run, movie, event.equals("click") ? Action.CLICK : Action.EXPOSURE);
  }

  void dismiss(long user, String run, long movie) {
    observe(user, run, movie, Action.DISMISS);
  }

  /** Only cards from one response can share a write. Validate the entire set before updating. */
  void expose(long user, String run, List<Long> movies) {
    var ids = new LinkedHashSet<>(movies);
    var rows = previous(user, run, ids);
    if (!rows.getFirst().enabled()) return;
    if (rows.size() != ids.size() || !run.equals(rows.getFirst().run())) throw missingCard();

    var orders = new StringBuilder();
    var args = new ArrayList<Object>();
    args.add(user);
    var fresh = new ArrayList<Long>();
    for (var row : rows) {
      if (row.nextExposure() == 0) continue;
      orders.append(" WHEN ? THEN ?");
      args.add(row.movie());
      args.add(row.nextExposure());
      fresh.add(row.movie());
    }
    if (fresh.isEmpty()) return;
    args.add(run);
    args.addAll(fresh);
    jdbc.update(
        "UPDATE recommendation_observations SET exposed_at=CURRENT_TIMESTAMP,exposure_user_id=?,"
            + " exposure_order=CASE movie_id" + orders + " END"
            + " WHERE run_id=? AND exposed_at IS NULL AND movie_id IN (" + marks(fresh.size()) + ")",
        args.toArray());
  }

  private enum Action { EXPOSURE, CLICK, DISMISS }

  private record Previous(
      boolean enabled, String run, Timestamp created, boolean clicked, boolean dismissed,
      long nextExposure, long movie) {}

  // The row for a disabled user is distinct from a missing card. Only a new exposure needs a
  // sequence number. Group by the index prefix so MySQL can skip to each film's maximum.
  private static final String PREVIOUS = """
      SELECT COALESCE(p.recommendation_tracking,TRUE), o.run_id, r.created_at,
             o.clicked_at IS NOT NULL, o.dismissed_at IS NOT NULL,
             CASE WHEN COALESCE(p.recommendation_tracking,TRUE)
                       AND o.run_id IS NOT NULL AND o.exposed_at IS NULL
                  THEN 1 + COALESCE(prev.last_order,0)
                  ELSE 0 END, o.movie_id
        FROM users u
        LEFT JOIN user_profiles p ON p.user_id=u.id
        LEFT JOIN recommendation_runs r ON r.user_id=u.id AND r.id=?
        LEFT JOIN recommendation_observations o ON o.run_id=r.id AND o.movie_id IN (%s)
        LEFT JOIN (SELECT movie_id, MAX(exposure_order) AS last_order
                     FROM recommendation_observations
                    WHERE exposure_user_id=? AND movie_id IN (%s)
                    GROUP BY movie_id, exposure_user_id) prev ON prev.movie_id=o.movie_id
       WHERE u.id=?
      """;

  private static String marks(int count) {
    return String.join(",", Collections.nCopies(count, "?"));
  }

  private List<Previous> previous(long user, String run, Set<Long> movies) {
    var args = new ArrayList<Object>();
    args.add(run);
    args.addAll(movies);
    args.add(user);
    args.addAll(movies);
    args.add(user);
    String placeholders = marks(movies.size());
    return jdbc.query(
        PREVIOUS.formatted(placeholders, placeholders),
        (r, n) -> new Previous(r.getBoolean(1), r.getString(2), r.getTimestamp(3), r.getBoolean(4),
            r.getBoolean(5), r.getLong(6), r.getLong(7)), args.toArray());
  }

  private static ResponseStatusException missingCard() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "推荐记录不存在");
  }

  private void observe(long user, String run, long movie, Action action) {
    var previous = previous(user, run, Set.of(movie)).getFirst();
    if (!previous.enabled()) return;
    if (!run.equals(previous.run())) {
      if (action == Action.DISMISS) return;
      throw missingCard();
    }
    if (action == Action.DISMISS && previous.created().before(RecommendationObservation.attributionCutoff())) return;
    boolean recorded = switch (action) {
      case EXPOSURE -> previous.nextExposure() == 0;
      case CLICK -> previous.clicked();
      case DISMISS -> previous.dismissed();
    };
    if (recorded) return;
    var assignments = new ArrayList<String>();
    var args = new ArrayList<Object>();
    if (previous.nextExposure() > 0) {
      assignments.add("exposure_order=?,exposure_user_id=?,exposed_at=CURRENT_TIMESTAMP");
      args.add(previous.nextExposure());
      args.add(user);
    }
    if (action == Action.CLICK) assignments.add("clicked_at=CURRENT_TIMESTAMP");
    if (action == Action.DISMISS) assignments.add("dismissed_at=CURRENT_TIMESTAMP");
    args.add(run);
    args.add(movie);
    jdbc.update(
        "UPDATE recommendation_observations SET " + String.join(",", assignments)
            + " WHERE run_id=? AND movie_id=?", args.toArray());
  }
}
