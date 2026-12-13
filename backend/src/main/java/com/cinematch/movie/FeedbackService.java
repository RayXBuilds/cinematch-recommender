package com.cinematch.movie;

import com.cinematch.auth.CurrentAccount;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class FeedbackService {
  private final JdbcTemplate jdbc;
  private final FeedbackMapper feedback;
  private final RecommendationObservation observations;

  public FeedbackService(
      JdbcTemplate jdbc, FeedbackMapper feedback, RecommendationObservation observations) {
    this.jdbc = jdbc;
    this.feedback = feedback;
    this.observations = observations;
  }

  public record Title(long id, String title) {}
  public record Page(List<Title> items, long total, int page, int size) {}

  public Page page(String username, int page, int size) {
    // Anchor the result on the authenticated account even when the requested page is empty.
    return jdbc.query(
        """
        SELECT (SELECT COUNT(*) FROM recommendation_feedback WHERE user_id=u.id) AS total,
               batch.id,batch.title
          FROM users u LEFT JOIN (
            SELECT f.user_id,m.id,m.title FROM users owner
              JOIN recommendation_feedback f ON f.user_id=owner.id
              JOIN movies m ON m.id=f.movie_id
             WHERE owner.username=? ORDER BY m.title,m.id LIMIT ? OFFSET ?
          ) batch ON batch.user_id=u.id
         WHERE u.username=? ORDER BY batch.title,batch.id
        """,
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          long total = rows.getLong("total");
          var items = new ArrayList<Title>();
          do {
            if (rows.getObject("id") == null) break;
            items.add(new Title(rows.getLong("id"), rows.getString("title")));
          } while (rows.next());
          return new Page(items, total, page, size);
        }, username, size, (page - 1) * size, username);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void hide(String username, long movie, String requestId) {
    long user = jdbc.query(
        "SELECT u.id,m.id FROM users u LEFT JOIN movies m ON m.id=? WHERE u.username=?",
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          if (rows.getObject(2) == null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这部电影暂时不在片库中");
          return rows.getLong(1);
        }, movie, username);
    // Take the observation lock before the feedback insert can acquire a foreign-key lock.
    observations.dismiss(user, requestId, movie);
    feedback.hide(user, movie);
  }
}
