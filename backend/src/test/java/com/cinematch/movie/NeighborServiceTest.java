package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.library.LibraryMapper.Signal;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:neighbors;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.recommender.train="
    })
@Transactional
class NeighborServiceTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired NeighborService service;
  @Autowired NeighborMapper mapper;
  @Autowired SqlSessionTemplate session;

  private void createUsers(int peers) {
    jdbc.batchUpdate(
        "INSERT INTO users(id,username,display_name,password_hash) VALUES(?,?,'Test','test')",
        IntStream.rangeClosed(1000, 1000 + peers)
            .mapToObj(i -> new Object[] {i, "neighbor" + i}).toList());
  }

  @Test
  void stagedReadPreservesBothLimitsIncludingAPartialWinningNeighbor() {
    createUsers(201);
    jdbc.batchUpdate(
        "INSERT INTO movies(id,title,original_title,release_year,genres,runtime,director,country,"
            + "synopsis,poster_url,backdrop_url)"
            + " VALUES(?,'Test','Film',2020,'Drama',120,'director','UK','','p','b')",
        IntStream.rangeClosed(1001, 1251).mapToObj(i -> new Object[] {i}).toList());
    jdbc.update("""
        INSERT INTO reviews(user_id,movie_id,stars)
        SELECT u.id,m.id,CASE WHEN u.id IN (1001,1200,1201) THEN 1+MOD(m.id,5) ELSE 3 END
        FROM users u CROSS JOIN movies m
        WHERE u.id BETWEEN 1001 AND 1201 AND m.id BETWEEN 1001 AND 1251
        """);
    jdbc.update("INSERT INTO reviews(user_id,movie_id,stars) VALUES"
        + "(1000,1001,2),(1000,1002,3),(1000,1003,4)");

    // All peers tie on overlap. Only 51 ratings remain for the 200th peer.
    var profiles = mapper.profiles(1000);
    assertEquals(200, profiles.size());
    assertEquals(new NeighborMapper.Profile(1200, 1001, 1051, 51, 3), profiles.getLast());
    var evidence = service.load(1000);
    var reference = jdbc.query(
        "SELECT user_id,movie_id,stars FROM reviews WHERE user_id BETWEEN 1001 AND 1200"
            + " ORDER BY user_id,movie_id LIMIT 50000",
        (r, n) -> new Signal(r.getLong(1), r.getLong(2), r.getInt(3)));
    assertEquals(NeighborService.score(evidence.reviews(), reference), evidence.scores());
    assertEquals(51, evidence.scores().size());
    assertFalse(evidence.scores().containsKey(1052L));

    // The last peer now has only two co-ratings inside the prefix and cannot contribute.
    jdbc.update("UPDATE reviews SET movie_id=1103 WHERE user_id=1000 AND movie_id=1003");
    // JDBC fixture writes bypass MyBatis inside this test's rollback transaction.
    session.clearCache();
    assertTrue(service.load(1000).scores().isEmpty());
  }

  @Test
  void smallPoolsPreserveMeanCenteringAndIgnoreIneligibleUsers() {
    createUsers(4);
    jdbc.update("""
        INSERT INTO reviews(user_id,movie_id,stars) VALUES
        (1000,1,1),(1000,2,3),(1000,3,5),
        (1001,1,1),(1001,2,3),(1001,3,5),(1001,4,5),
        (1002,1,1),(1002,2,3),(1002,3,5),(1002,4,4),(1002,5,1),
        (1003,1,1),(1003,2,3),(1003,4,1),
        (1004,1,5),(1004,2,3),(1004,3,1),(1004,4,1)
        """);
    var scores = service.load(1000).scores();
    double similarity = 3.0 / 11;
    assertEquals(similarity * (1.5 + 1.2) / (2 * similarity + 1.5), scores.get(4L), 1e-12);
    assertFalse(scores.containsKey(5L));
    jdbc.update("UPDATE reviews SET stars=3 WHERE user_id=1000");
    session.clearCache();
    assertTrue(service.load(1000).scores().isEmpty());
  }
}
