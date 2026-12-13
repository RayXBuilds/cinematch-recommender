package com.cinematch.config;

import com.zaxxer.hikari.HikariDataSource;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.*;

/** The servlet container keeps its default in-memory sessions unless explicitly opted in. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.session.jdbc-enabled", havingValue = "true")
@EnableJdbcHttpSession
public class SharedSessionConfig {
  @Bean
  @Primary
  RequestSessions<?> requestSessions(JdbcIndexedSessionRepository repository) {
    return new RequestSessions<>(repository);
  }

  @Bean(defaultCandidate = false)
  TransactionOperations springSessionTransactionOperations(
      PlatformTransactionManager manager, DataSource source) {
    var isolated = new TransactionTemplate(manager);
    isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    // In spring-session-jdbc 4.0.5 only single-statement lookups and expiry cleanup use
    // execute(). This is an implementation detail. Fall back on upgrade until rechecked.
    String version = JdbcIndexedSessionRepository.class.getPackage().getImplementationVersion();
    if (!"4.0.5".equals(version) || !(source instanceof HikariDataSource pool)) return isolated;
    return new TransactionOperations() {
      @Override
      public <T> T execute(TransactionCallback<T> action) {
        if (!pool.isAutoCommit() || TransactionSynchronizationManager.isSynchronizationActive()
            || TransactionSynchronizationManager.isActualTransactionActive()
            || TransactionSynchronizationManager.hasResource(source)) return isolated.execute(action);
        return TransactionOperations.withoutTransaction().execute(action);
      }

      @Override
      public void executeWithoutResult(Consumer<TransactionStatus> action) {
        // Saving the session and its attributes must remain atomic.
        isolated.executeWithoutResult(action);
      }
    };
  }

  @Bean
  SessionRepositoryCustomizer<JdbcIndexedSessionRepository> sessionTimeout(ServerProperties server) {
    var timeout = server.getServlet().getSession().getTimeout();
    return repository -> repository.setDefaultMaxInactiveInterval(timeout);
  }

  @Bean
  CookieSerializer sessionCookies(ServerProperties server) {
    var cookie = server.getServlet().getSession().getCookie();
    var serializer = new DefaultCookieSerializer();
    serializer.setCookieName("JSESSIONID");
    serializer.setUseHttpOnlyCookie(true);
    if (Boolean.TRUE.equals(cookie.getSecure())) serializer.setUseSecureCookie(true);
    if (cookie.getSameSite() != null) serializer.setSameSite(cookie.getSameSite().attributeValue());
    return serializer;
  }
}
