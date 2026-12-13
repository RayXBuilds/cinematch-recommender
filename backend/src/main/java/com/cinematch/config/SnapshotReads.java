package com.cinematch.config;

import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Keep related reads on the same view of all tables, without changing write transactions. */
@Component
public class SnapshotReads {
  private final TransactionTemplate transaction;

  public SnapshotReads(
      PlatformTransactionManager manager, @Value("${spring.datasource.url}") String url) {
    transaction = new TransactionTemplate(manager);
    transaction.setReadOnly(true);
    // H2 repeatable read snapshots each table on first access. MySQL InnoDB snapshots all
    // consistent reads together, and SERIALIZABLE there would introduce locking reads.
    transaction.setIsolationLevel(
        url.startsWith("jdbc:h2:")
            ? TransactionDefinition.ISOLATION_SERIALIZABLE
            : TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public <T> T read(Supplier<T> query) {
    return transaction.execute(status -> query.get());
  }
}
