package com.cinematch.movie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.cinematch.catalog.CatalogRevision;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:search;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.catalog.revision-poll-ms=3600000",
      "app.recommender.train="
    })
class MovieSearchTest {
  @Autowired MovieSearch service;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactions;
  @Autowired CatalogRevision revision;
  @Autowired CatalogCache catalog;

  private long version() {
    return jdbc.queryForObject("SELECT revision FROM catalog_revision WHERE id=1", Long.class);
  }

  private MovieSearch.Query query(String q, int page, int size) {
    return new MovieSearch.Query(q, "", "popular", page, size, 0, 0, 0);
  }

  @Test
  void sharedSearchIsImmutableAndDoesNotExposeUncommittedData() {
    var query = query("Interstellar", 1, 12);
    var page = service.search(query);
    var original = catalog.candidates();
    long before = version();
    assertEquals(1, page.total());
    assertThrows(UnsupportedOperationException.class, page.items()::clear);
    assertSame(page, service.search(query("  Interstellar  ", 1, 12)));
    new TransactionTemplate(transactions).executeWithoutResult(status -> {
      jdbc.update("UPDATE movies SET listed=FALSE WHERE id=1");
      revision.recordChange();
      assertEquals(before + 1, version());
      assertEquals(0, service.search(query).total());
      assertFalse(catalog.candidates().stream().anyMatch(m -> m.id() == 1));
      status.setRollbackOnly();
    });
    assertEquals(before, version());
    assertSame(original, catalog.candidates());
    assertSame(page, service.search(query));
    assertEquals(1, service.search(query("Interstellar", 99, 12)).total());
    assertTrue(service.search(query("Interstellar", 99, 12)).items().isEmpty());
  }

  @Test
  void onePollSeesMultipleRemoteCommitsAndRefreshesAllPublicSnapshots() {
    var tx = new TransactionTemplate(transactions);
    // A different process writes to the same database but cannot deliver our in-memory events.
    var remote = new CatalogRevision(jdbc, ignored -> {});
    var query = query("Interstellar", 1, 12);
    var page = service.search(query);
    var featured = catalog.featured();
    var candidates = catalog.candidates();
    assertEquals(1, page.total());
    try {
      tx.executeWithoutResult(status -> {
        jdbc.update("UPDATE movies SET listed=FALSE WHERE id=1");
        remote.recordChange();
      });
      tx.executeWithoutResult(status -> remote.recordChange());
      assertSame(page, service.search(query));
      revision.refresh();
      assertEquals(0, service.search(query).total());
      assertNotSame(featured, catalog.featured());
      assertNotSame(candidates, catalog.candidates());
      assertFalse(catalog.candidates().stream().anyMatch(m -> m.id() == 1));
      var refreshed = service.search(query);
      revision.refresh();
      assertSame(refreshed, service.search(query));
    } finally {
      tx.executeWithoutResult(status -> {
        jdbc.update("UPDATE movies SET listed=TRUE WHERE id=1");
        revision.recordChange();
      });
    }
    var restored = service.search(query);
    assertEquals(1, restored.total());
    revision.refresh();
    assertSame(restored, service.search(query));
  }

  @Test
  void singleKeywordScanAndShortPagesDoNotNeedAnExtraCount() {
    service.invalidate(new CatalogRevision.Changed(0));
    jdbc.execute("SET QUERY_STATISTICS TRUE");
    try {
      var hit = query("Interstellar", 1, 1);
      assertEquals(1, service.search(hit).total());
      assertEquals(1, movieQueries());
      assertEquals(1, service.search(hit).total());
      assertEquals(1, movieQueries());
      assertEquals(0, service.search(query("no matches", 1, 12)).total());
      assertEquals(2, movieQueries());
      var tail = service.search(query("", 2, 12));
      assertEquals(18, tail.total());
      assertEquals(6, tail.items().size());
      assertEquals(3, movieQueries());
      assertEquals(18, service.search(query("", 1, 12)).total());
      assertEquals(5, movieQueries());
    } finally {
      jdbc.execute("SET QUERY_STATISTICS FALSE");
    }
  }

  private long movieQueries() {
    return jdbc.queryForObject(
        "SELECT COALESCE(SUM(execution_count),0) FROM information_schema.query_statistics"
            + " WHERE sql_statement LIKE 'SELECT % FROM movies %'"
            + " AND sql_statement NOT LIKE '%query_statistics%'", Long.class);
  }

  @Test
  void databaseUnavailableIsRetryableAndNotCached() {
    var unavailable = mock(PlatformTransactionManager.class);
    when(unavailable.getTransaction(any())).thenThrow(new CannotCreateTransactionException("test"));
    var search = new MovieSearch(jdbc, unavailable);
    for (int i = 0; i < 2; i++) {
      var error = assertThrows(ResponseStatusException.class, () -> search.search(query("", 1, 12)));
      assertEquals(503, error.getStatusCode().value());
    }
    verify(unavailable, times(2)).getTransaction(any());
  }
}
