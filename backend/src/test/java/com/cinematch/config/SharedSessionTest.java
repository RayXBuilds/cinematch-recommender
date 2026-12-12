package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.CineMatchApplication;
import java.net.*;
import java.net.http.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Two separate servlet containers, security chains and connection pools on one disposable DB. */
class SharedSessionTest {
  private final String database =
      "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
  private final JsonMapper json = JsonMapper.builder().build();
  private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
  private final HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();

  private ConfigurableApplicationContext start() {
    return new SpringApplicationBuilder(CineMatchApplication.class)
        .run(
            "--server.port=0",
            "--server.address=127.0.0.1",
            "--server.servlet.session.timeout=42m",
            "--server.servlet.session.cookie.secure=false",
            "--spring.datasource.url=" + database,
            "--spring.datasource.username=sa",
            "--spring.datasource.password=",
            "--app.catalog.import-file=",
            "--app.recommender.train=",
            "--app.admin.username=shared_admin",
            "--app.admin.password=Shared-fixture-18",
            "--app.session.jdbc-enabled=true");
  }

  private static HttpRequest.Builder request(ConfigurableApplicationContext node, String path) {
    String port = node.getEnvironment().getRequiredProperty("local.server.port");
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path));
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest.Builder withCsrf(ConfigurableApplicationContext node, String path)
      throws Exception {
    var token = json.readTree(send(request(node, "session")).body()).get("csrfToken").asText();
    return request(node, path).header("X-XSRF-TOKEN", token);
  }

  private String login(ConfigurableApplicationContext node) throws Exception {
    var login = send(withCsrf(node, "auth/login")
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString("username=shared_admin&password=Shared-fixture-18")));
    assertEquals(200, login.statusCode());
    String cookie = login.headers().allValues("Set-Cookie").stream()
        .filter(value -> value.startsWith("JSESSIONID=")).findFirst().orElseThrow();
    assertTrue(cookie.contains("HttpOnly"));
    assertTrue(cookie.contains("SameSite=Lax"));
    return cookie.split(";", 2)[0];
  }

  @Test
  void sharesIdentityAndEnforcesExpiryAndLogoutAcrossRestarts() throws Exception {
    try (browser; var second = start()) {
      var jdbc = second.getBean(JdbcTemplate.class);
      String session;
      try (var first = start()) {
        assertEquals(401, send(request(second, "admin/stats")).statusCode());
        session = login(first);
        assertEquals(200, send(request(second, "admin/stats")).statusCode());
        assertEquals(42 * 60, jdbc.queryForObject(
            "SELECT MAX_INACTIVE_INTERVAL FROM SPRING_SESSION WHERE PRINCIPAL_NAME='shared_admin'",
            Integer.class));
      }
      try (var restarted = start()) {
        assertEquals(200, send(request(restarted, "admin/stats")).statusCode());
        assertEquals(200, send(withCsrf(second, "auth/logout")
            .POST(HttpRequest.BodyPublishers.noBody())).statusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION", Integer.class));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM SPRING_SESSION_ATTRIBUTES", Integer.class));
        try (var oldBrowser = HttpClient.newHttpClient()) {
          var old = request(restarted, "admin/stats").header("Cookie", session).build();
          assertEquals(401, oldBrowser.send(old, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        login(second);
        assertEquals(1, jdbc.update("UPDATE SPRING_SESSION SET LAST_ACCESS_TIME=0, EXPIRY_TIME=0"
            + " WHERE PRINCIPAL_NAME='shared_admin'"));
        assertEquals(401, send(request(restarted, "admin/stats")).statusCode());
      }
    }
  }
}
