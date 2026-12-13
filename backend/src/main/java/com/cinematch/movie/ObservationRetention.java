package com.cinematch.movie;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Online reservation and scheduled cleanup have different transaction boundaries. */
@Component
public final class ObservationRetention {
  static final int LIMIT = 200;
  private static final int PRUNE_BATCH = 100;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate batch;

  public ObservationRetention(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    batch = new TransactionTemplate(transactions);
  }

  static Timestamp expiry() {
    return Timestamp.from(Instant.now().minus(Duration.ofDays(90)));
  }

  private record History(boolean enabled, long size, boolean expired, String oldest) {}
  private record Boundary(String id, Timestamp created) {}

  private static final String CHECK = """
      SELECT COALESCE(p.recommendation_tracking, TRUE),
             (SELECT COUNT(*) FROM recommendation_runs WHERE user_id=u.id),
             EXISTS (SELECT 1 FROM recommendation_runs WHERE user_id=u.id AND created_at<?),
             (SELECT id FROM recommendation_runs WHERE user_id=u.id ORDER BY created_at,id LIMIT 1)
        FROM users u
        LEFT JOIN user_profiles p ON p.user_id=u.id
       WHERE u.id=?
      """;

  // Each scheduled batch commits independently, even when the pool disables auto-commit.
  @Scheduled(fixedDelay = 86400000, initialDelay = 60000)
  public void prune() {
    Timestamp cutoff = expiry();
    boolean more;
    do {
      more = Boolean.TRUE.equals(batch.execute(status -> pruneBatch(cutoff)));
    } while (more);
  }

  private boolean pruneBatch(Timestamp cutoff) {
    var ids = jdbc.queryForList(
        "SELECT id FROM recommendation_runs WHERE created_at<? ORDER BY created_at,id LIMIT ?",
        String.class, cutoff, PRUNE_BATCH);
    if (ids.isEmpty()) return false;
    var args = new Object[ids.size() + 1];
    args[0] = cutoff;
    for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
    jdbc.update(
        "DELETE FROM recommendation_runs WHERE created_at<? AND id IN ("
            + String.join(",", Collections.nCopies(ids.size(), "?")) + ")", args);
    // Another instance may already have deleted some of the selected rows.
    return ids.size() == PRUNE_BATCH;
  }

  // Called under the user's row lock, in the same transaction as both inserts.
  static boolean reserve(JdbcTemplate jdbc, long user) {
    Timestamp expiry = expiry();
    var history = jdbc.queryForObject(
        CHECK, (r, n) -> new History(r.getBoolean(1), r.getLong(2), r.getBoolean(3), r.getString(4)),
        expiry, user);
    if (!history.enabled()) return false;
    long remaining = history.size();
    if (history.expired()) {
      remaining -= jdbc.update(
          "DELETE FROM recommendation_runs WHERE user_id=? AND created_at<?", user, expiry);
    }
    // Select before inserting so the new request survives even when timestamps tie.
    if (remaining < LIMIT) return true;
    if (!history.expired() && remaining == LIMIT) {
      jdbc.update("DELETE FROM recommendation_runs WHERE id=? AND user_id=?", history.oldest(), user);
      return true;
    }
    // Repair an overfull history in one range delete.
    var rows = jdbc.query(
        "SELECT id, created_at FROM recommendation_runs WHERE user_id=?"
            + " ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET ?",
        (r, n) -> new Boundary(r.getString(1), r.getTimestamp(2)), user, LIMIT - 1);
    if (rows.isEmpty()) return true; // The daily expiry job may also have removed old rows.
    var boundary = rows.getFirst();
    jdbc.update(
        "DELETE FROM recommendation_runs WHERE user_id=?"
            + " AND (created_at<? OR (created_at=? AND id<=?))",
        user, boundary.created(), boundary.created(), boundary.id());
    return true;
  }
}
