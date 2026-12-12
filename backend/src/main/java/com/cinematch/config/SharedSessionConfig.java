package com.cinematch.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/** The servlet container keeps its default in-memory sessions unless explicitly opted in. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.session.jdbc-enabled", havingValue = "true")
@EnableJdbcHttpSession
public class SharedSessionConfig {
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
