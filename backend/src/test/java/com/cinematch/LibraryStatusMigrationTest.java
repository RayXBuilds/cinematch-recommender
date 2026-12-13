package com.cinematch;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LibraryStatusMigrationTest {
  @Test
  void recentIndexesPreserveExistingEntriesAndReviewOnlyMovies(@TempDir Path directory)
      throws Exception {
    String url =
        "jdbc:h2:file:" + directory.resolve("history") + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    var schema = Flyway.configure().dataSource(url, "sa", "")
        .locations("classpath:db/migration", "classpath:db/h2");
    schema.target("17").load().migrate();
    try (var connection = DriverManager.getConnection(url, "sa", "");
        var sql = connection.createStatement()) {
      sql.executeUpdate("INSERT INTO users(username,display_name,password_hash) VALUES('viewer','A','x')");
      sql.executeUpdate("""
          INSERT INTO library_entries(user_id,movie_id,status,updated_at)
          VALUES (1,1,'WATCHLIST','2025-01-01 10:00:00'),(1,2,'WATCHED','2025-01-01 10:00:00')
          """);
      sql.executeUpdate("INSERT INTO reviews(user_id,movie_id,stars,body) VALUES (1,3,5,'保留短评')");
    }
    schema.target("latest").load().migrate();
    try (var connection = DriverManager.getConnection(url, "sa", "");
        var sql = connection.createStatement()) {
      try (var rows = sql.executeQuery("SELECT movie_id,status FROM library_entries WHERE user_id=1"
          + " ORDER BY updated_at DESC,movie_id DESC")) {
        assertTrue(rows.next());
        assertEquals(2, rows.getLong(1));
        assertEquals("WATCHED", rows.getString(2));
        assertTrue(rows.next());
        assertEquals(1, rows.getLong(1));
        assertEquals("WATCHLIST", rows.getString(2));
        assertFalse(rows.next());
      }
      try (var rows = sql.executeQuery("SELECT stars,body FROM reviews WHERE user_id=1 AND movie_id=3")) {
        assertTrue(rows.next());
        assertEquals(5, rows.getInt(1));
        assertEquals("保留短评", rows.getString(2));
      }
    }
  }

  @Test
  void statusConstraintSurvivesClosingMigrationConnections(@TempDir Path directory)
      throws Exception {
    String url =
        "jdbc:h2:file:" + directory.resolve("library") + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    // Keep the same database open while Flyway releases all its own connections.
    try (Connection keeper = DriverManager.getConnection(url, "sa", "")) {
      Flyway.configure()
          .dataSource(url, "sa", "")
          .locations("classpath:db/migration", "classpath:db/h2")
          .load()
          .migrate();
      try (var connection = DriverManager.getConnection(url, "sa", "");
          var stmt = connection.createStatement()) {
        stmt.executeUpdate("INSERT INTO users(username,display_name,password_hash) VALUES('a','A','x')");
        stmt.executeUpdate("INSERT INTO library_entries(user_id,movie_id,status) VALUES(1,1,'WATCHLIST')");
        assertEquals(1, stmt.executeUpdate("UPDATE library_entries SET status='WATCHED' WHERE user_id=1"));
        var failure =
            assertThrows(
                SQLException.class,
                () -> stmt.executeUpdate("UPDATE library_entries SET status='UNKNOWN' WHERE user_id=1"));
        assertEquals("23513", failure.getSQLState());
      }
      assertTrue(keeper.isValid(1));
    }
  }
}
