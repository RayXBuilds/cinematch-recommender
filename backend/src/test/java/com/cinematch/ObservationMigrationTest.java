package com.cinematch;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.DriverManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class ObservationMigrationTest {
  @Test
  void upgradesExistingExposuresWithoutChangingOrdersOrMarkingUnseenCards() throws Exception {
    String url = "jdbc:h2:mem:observe_upgrade;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    var config = Flyway.configure()
        .dataSource(url, "sa", "")
        .locations("classpath:db/migration", "classpath:db/h2");
    try (var keeper = DriverManager.getConnection(url, "sa", "");
        var sql = keeper.createStatement()) {
      config.target("15").load().migrate();
      sql.executeUpdate("""
          INSERT INTO users(username,display_name,password_hash) VALUES ('a','A','x'),('b','B','x')
          """);
      sql.executeUpdate("""
          INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment)
          VALUES ('a',1,'test','balanced','new'),('b',2,'test','balanced','new')
          """);
      sql.executeUpdate("""
          INSERT INTO recommendation_observations(run_id,movie_id,position,exposed_at,exposure_order)
          VALUES ('a',1,1,CURRENT_TIMESTAMP,4),('a',2,2,NULL,0),('b',1,1,CURRENT_TIMESTAMP,0)
          """);
      config.target("latest").load().migrate();
      try (var rows = sql.executeQuery("""
          SELECT exposure_user_id, exposure_order FROM recommendation_observations
          ORDER BY run_id, movie_id
          """)) {
        assertTrue(rows.next());
        assertEquals(1L, rows.getLong(1));
        assertEquals(4L, rows.getLong(2));
        assertTrue(rows.next());
        assertNull(rows.getObject(1));
        assertTrue(rows.next());
        assertEquals(2L, rows.getLong(1));
        assertEquals(0L, rows.getLong(2));
        assertFalse(rows.next());
      }
    }
  }
}
