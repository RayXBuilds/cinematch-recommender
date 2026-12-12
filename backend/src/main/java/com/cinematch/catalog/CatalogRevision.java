package com.cinematch.catalog;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionalEventListener;

/** The database row travels with the catalog write. Reads stay entirely off the request path. */
@Component
public class CatalogRevision {
  public record Changed(long revision) {}

  private final JdbcTemplate jdbc;
  private final ApplicationEventPublisher events;
  private final AtomicLong observed = new AtomicLong();

  public CatalogRevision(JdbcTemplate jdbc, ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.events = events;
  }

  private long current() {
    return jdbc.queryForObject("SELECT revision FROM catalog_revision WHERE id=1", Long.class);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void recordChange() {
    jdbc.update("UPDATE catalog_revision SET revision=revision+1 WHERE id=1");
    events.publishEvent(new Changed(current()));
  }

  @TransactionalEventListener(fallbackExecution = true)
  public void acknowledge(Changed change) {
    // Commit callbacks from concurrent writers can arrive out of order.
    observed.accumulateAndGet(change.revision(), Math::max);
  }

  @Scheduled(fixedDelayString = "${app.catalog.revision-poll-ms:5000}")
  public void refresh() {
    long revision = current();
    if (revision > observed.get()) events.publishEvent(new Changed(revision));
  }
}
