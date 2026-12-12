package com.cinematch.recommender;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** One training slot per database. Run IDs are never reused, even after a timeout. */
final class TrainingLease {
  static final class Busy extends ResponseStatusException {
    Busy() {
      super(HttpStatus.CONFLICT, "已有训练任务正在执行");
    }
  }

  static final int HEARTBEAT_SECONDS = 20;
  private static final String DEADLINE = "TIMESTAMPADD(SECOND,90,CURRENT_TIMESTAMP(3))";
  private static final String ACTIVE = "status IN ('QUEUED','RUNNING')";
  private static final String VALID = " AND lease_until>CURRENT_TIMESTAMP(3)";
  private static final String EXPIRED =
      ACTIVE + " AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(3))";
  private static final String FAILURE =
      "UPDATE recommendation_models SET status='FAILED',lease_until=NULL,"
          + "error_message=?,completed_at=CURRENT_TIMESTAMP WHERE id=? AND ";
  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  TrainingLease(JdbcTemplate jdbc, TransactionTemplate transactions) {
    this.jdbc = jdbc;
    this.transactions = transactions;
  }

  void lockRegistry() {
    jdbc.queryForObject(
        "SELECT id FROM recommendation_model_state WHERE id=1 FOR UPDATE", Integer.class);
  }

  void reserve(String id, String dataset, String parameters) {
    transactions.executeWithoutResult(
        tx -> {
          lockRegistry();
          recover();
          if (jdbc.queryForObject(
                  "SELECT COUNT(*) FROM recommendation_models WHERE " + ACTIVE, Integer.class)
              > 0)
            throw new Busy();
          if (jdbc.queryForObject("SELECT COUNT(*) FROM recommendation_models", Integer.class) >= 10)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "最多保留 10 个模型任务，请删除不再需要的非活动版本");
          jdbc.update(
              "INSERT INTO recommendation_models(id,dataset,status,parameters_json,lease_until)"
                  + " VALUES(?,?,'QUEUED',?," + DEADLINE + ")",
              id, dataset, parameters);
        });
  }

  void recover() {
    // Idle instances only read. Recheck the deadline when writing, in case of concurrent changes.
    for (String id : jdbc.queryForList(
        "SELECT id FROM recommendation_models WHERE " + EXPIRED, String.class))
      jdbc.update(FAILURE + EXPIRED, "训练任务已失去心跳，请重新创建任务", id);
  }

  void heartbeat(String id) {
    if (id == null
        || jdbc.update(
                "UPDATE recommendation_models SET lease_until=" + DEADLINE
                    + " WHERE id=? AND " + ACTIVE + VALID, id)
            == 0)
      recover();
  }

  void begin(String id) {
    requireOwner(jdbc.update(
        "UPDATE recommendation_models SET status='RUNNING' WHERE id=? AND status='QUEUED'" + VALID,
        id));
  }

  void progress(String id, int iteration) {
    requireOwner(jdbc.update(
        "UPDATE recommendation_models SET iteration=? WHERE id=? AND status='RUNNING'" + VALID,
        iteration, id));
  }

  void complete(String id, String summary, String artifact, String mappings) {
    requireOwner(jdbc.update(
        "UPDATE recommendation_models SET status='READY',lease_until=NULL,summary_json=?,"
            + "artifact_json=?,mappings_json=?,completed_at=CURRENT_TIMESTAMP"
            + " WHERE id=? AND status='RUNNING'" + VALID,
        summary, artifact, mappings, id));
  }

  void fail(String id, String message) {
    jdbc.update(FAILURE + ACTIVE + VALID, message.substring(0, Math.min(500, message.length())), id);
  }

  private static void requireOwner(int updates) {
    if (updates != 1) throw new IllegalStateException("训练任务已过期或停止");
  }
}
