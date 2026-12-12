package com.cinematch;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LibraryStatusMigrationTest {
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
