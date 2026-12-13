package com.cinematch.movie;

import com.cinematch.auth.CurrentAccount;
import com.cinematch.auth.ProfileMapper.Preferences;
import com.cinematch.library.LibraryMapper.Entry;
import com.cinematch.library.LibraryMapper.Review;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

/** Read the active viewer's private signals in one round trip inside the ranking snapshot. */
@Repository
public class RecommendationHistory {
  private final JdbcTemplate jdbc;

  public RecommendationHistory(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  record State(Preferences preferences, List<Entry> entries, List<Review> reviews, Set<Long> hidden) {}

  // Keep review-only and unlisted movies. Drive the join from the two account indexes,
  // as for the full library, but omit synopses, artwork and other presentation fields.
  List<MovieProfile.Saved> movies(long user) {
    return jdbc.query(
        """
        SELECT m.id, m.title, m.release_year, m.genres, m.director, m.country, m.source_url
          FROM (SELECT movie_id FROM library_entries WHERE user_id=?
                UNION SELECT movie_id FROM reviews WHERE user_id=?) saved
          LEFT JOIN movies m ON m.id=saved.movie_id ORDER BY m.id
        """,
        (row, index) -> saved(row), user, user);
  }

  private static MovieProfile.Saved saved(ResultSet row) throws SQLException {
    return new MovieProfile.Saved(
        row.getLong("id"), row.getString("title"), row.getInt("release_year"),
        row.getString("genres"), row.getString("director"), row.getString("country"),
        row.getString("source_url"));
  }

  // The status response needs movie identities and stars, not review bodies or recency.
  // Keep one row for an empty account, and none for a deleted account.
  RecommendationReader.History status(String username) {
    return jdbc.query(
        """
        SELECT m.id, m.title, m.release_year, m.genres, m.director, m.country, m.source_url, r.stars
          FROM users u
          LEFT JOIN (
            SELECT l.user_id,l.movie_id FROM library_entries l
              JOIN users owner ON owner.id=l.user_id WHERE owner.username=?
            UNION
            SELECT a.user_id,a.movie_id FROM reviews a
              JOIN users owner ON owner.id=a.user_id WHERE owner.username=?
          ) saved ON saved.user_id=u.id
          LEFT JOIN movies m ON m.id=saved.movie_id
          LEFT JOIN reviews r ON r.user_id=u.id AND r.movie_id=saved.movie_id
         WHERE u.username=? ORDER BY m.id
        """,
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          var movies = new ArrayList<MovieProfile.Saved>();
          var reviews = new ArrayList<Review>();
          do {
            if (rows.getObject("id") == null) break;
            var movie = saved(rows);
            movies.add(movie);
            int stars = rows.getInt("stars");
            if (!rows.wasNull()) reviews.add(new Review(movie.id(), stars, ""));
          } while (rows.next());
          return new RecommendationReader.History(movies, reviews);
        }, username, username, username);
  }

  // A watchlist entry alone must not exclude a film from starter ratings.
  Set<Long> starterExclusions(String username) {
    return jdbc.query(
        """
        SELECT f.movie_id FROM users u LEFT JOIN recommendation_feedback f ON f.user_id=u.id
         WHERE u.username=?
        UNION ALL
        SELECT r.movie_id FROM users u JOIN reviews r ON r.user_id=u.id WHERE u.username=?
        """,
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          var ids = new HashSet<Long>();
          do {
            long id = rows.getLong(1);
            if (!rows.wasNull()) ids.add(id);
          } while (rows.next());
          return ids;
        }, username, username);
  }

  // Each list has its own order. Number the rows before UNION ALL so the database can
  // stream the branches without sorting profile and hidden records into the same result.
  private static final String SIGNALS = """
      SELECT 0 AS source_kind, NULL AS movie_id, NULL AS list_position,
             COALESCE(p.preferred_genres, '') AS genres, COALESCE(p.recommendation_tracking, TRUE) AS tracking,
             NULL AS status, NULL AS stars
        FROM users u LEFT JOIN user_profiles p ON p.user_id=u.id WHERE u.id=?
      UNION ALL
      SELECT 1, movie_id, ROW_NUMBER() OVER (ORDER BY updated_at DESC, movie_id DESC), NULL, NULL, status, NULL
        FROM library_entries WHERE user_id=?
      UNION ALL
      SELECT 2, movie_id, ROW_NUMBER() OVER (ORDER BY updated_at DESC, movie_id DESC), NULL, NULL, NULL, stars
        FROM reviews WHERE user_id=?
      UNION ALL
      SELECT 3, movie_id, NULL, NULL, NULL, NULL, NULL FROM recommendation_feedback WHERE user_id=?
      """;

  // JDBC may deliver numbered rows out of order. ROW_NUMBER starts at one for each list.
  static <T> void putAtPosition(List<T> list, int position, T value) {
    if (position == list.size() + 1) {
      list.add(value);
      return;
    }
    while (list.size() < position) list.add(null);
    list.set(position - 1, value);
  }

  State read(long user) {
    return jdbc.query(
        SIGNALS,
        rows -> {
          Preferences preferences = null;
          var entries = new ArrayList<Entry>();
          var reviews = new ArrayList<Review>();
          var hidden = new HashSet<Long>();
          while (rows.next()) {
            switch (rows.getInt("source_kind")) {
              case 0 ->
                  preferences = new Preferences(rows.getString("genres"), rows.getBoolean("tracking"));
              case 1 -> putAtPosition(
                  entries, rows.getInt("list_position"),
                  new Entry(rows.getLong("movie_id"), rows.getString("status")));
              case 2 -> putAtPosition(
                  reviews, rows.getInt("list_position"),
                  new Review(rows.getLong("movie_id"), rows.getInt("stars"), ""));
              case 3 -> hidden.add(rows.getLong("movie_id"));
              default -> throw new IllegalStateException("未知的推荐历史类型");
            }
          }
          if (preferences == null)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录");
          return new State(preferences, List.copyOf(entries), List.copyOf(reviews), Set.copyOf(hidden));
        },
        user, user, user, user);
  }
}
