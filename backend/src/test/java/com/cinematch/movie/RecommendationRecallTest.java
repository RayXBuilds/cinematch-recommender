package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.admin.AdminController;
import com.cinematch.catalog.CatalogRevision;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:recall;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.catalog.import-file=",
      "app.recommender.train=",
      "app.admin.username=",
      "app.admin.password="
    })
class RecommendationRecallTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired TransactionTemplate tx;
  @Autowired CatalogRevision revision;
  @Autowired CatalogCache catalog;
  @Autowired AdminController admin;
  @Autowired RecommendationController api;

  private static final String INSERT =
      "INSERT INTO movies(id,title,original_title,release_year,genres,runtime,rating,rating_count,"
          + "director,country,synopsis,poster_url,backdrop_url,listed)"
          + " VALUES(?,'测试','Fixture',2025,?,?,8,?,'导演','中国','简介','/p','/b',?)";

  @Test
  void rareMatchesSurviveThePopularityCapAndStillRespectExclusionsAndVisibility() {
    tx.executeWithoutResult(status -> {
      jdbc.update("UPDATE movies SET listed=FALSE");
      var rows = new ArrayList<Object[]>();
      for (int id = 1000; id < 6000; id++)
        rows.add(new Object[] {id, "剧情", 150, 10000, true});
      rows.add(new Object[] {6000, "音乐剧", 95, 9999, true});
      rows.add(new Object[] {6001, "剧情 / 音乐、爱情", 90, 40, true});
      rows.add(new Object[] {6002, "音乐", 91, 60, true});
      rows.add(new Object[] {6003, "动作|音乐", 0, 30, true});
      rows.add(new Object[] {6004, "音乐", 60, 80, false});
      jdbc.batchUpdate(INSERT, rows);
      revision.recordChange();
    });
    var baseline = catalog.candidates();
    assertEquals(5000, baseline.size());
    assertEquals(5999L, baseline.getLast().id());
    assertEquals(5000, catalog.candidates(Set.of("剧情"), 0).size());
    assertEquals(List.of(6002L, 6001L, 6003L),
        catalog.candidates(Set.of("音乐"), 0).stream().map(Movie::id).toList());
    assertEquals(6001L, api.page(null, "explore", "喜剧,音乐", 90, "")
        .picks().getFirst().movie().id());
    assertTrue(api.recommendations(null, "balanced", "音乐", 90, "6001").isEmpty());
    assertEquals(6001L, api.recommendations(null, "balanced", "", 90, "")
        .getFirst().movie().id());
    assertSame(baseline, catalog.candidates());
    admin.visibility(6001, new AdminController.Visibility(false));
    assertTrue(api.recommendations(null, "balanced", "", 90, "").isEmpty());
    admin.visibility(6004, new AdminController.Visibility(true));
    assertEquals(6004L, api.recommendations(null, "balanced", "音乐", 90, "")
        .getFirst().movie().id());
  }
}
