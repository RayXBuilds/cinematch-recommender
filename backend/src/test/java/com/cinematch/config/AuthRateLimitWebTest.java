package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;

import java.net.*;
import java.net.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:auth_limits;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "server.servlet.session.cookie.secure=false",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.recommender.train=",
      "app.auth.rate-limit.enabled=true",
      "app.auth.rate-limit.login-per-minute=2",
      "app.auth.rate-limit.register-per-minute=1"
    })
class AuthRateLimitWebTest {
  @LocalServerPort int port;
  private final JsonMapper json = JsonMapper.builder().build();
  private final HttpClient client =
      HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path));
  }

  private HttpResponse<String> submit(String action, String body, boolean csrf) throws Exception {
    var post = request("auth/" + action)
        .header("Content-Type", body.startsWith("{")
            ? "application/json" : "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    if (csrf) {
      var session = client.send(request("session").GET().build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(200, session.statusCode());
      post.header("X-XSRF-TOKEN", json.readTree(session.body()).path("csrfToken").asText());
    }
    return client.send(post.build(), HttpResponse.BodyHandlers.ofString());
  }

  private void limited(HttpResponse<String> response, int maxSeconds) {
    assertEquals(429, response.statusCode());
    long seconds = response.headers().firstValueAsLong("Retry-After").orElseThrow();
    assertTrue(seconds > 0 && seconds <= maxSeconds);
    assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
    var payload = json.readTree(response.body());
    assertEquals(1, payload.size());
    assertTrue(payload.path("message").asText().contains(seconds + " 秒"));
  }

  @Test
  void csrfPrecedesSeparateLoginAndRegistrationLimitsAndLogoutRemainsAvailable() throws Exception {
    String registration = """
        {"username":"viewer_limit","displayName":"测试","password":"Local-test-235!"}
        """;
    String login = "username=viewer_limit&password=Local-test-235!";
    assertEquals(403, submit("register", registration, false).statusCode());
    assertEquals(201, submit("register", registration, true).statusCode());
    limited(submit("register", registration, true), 60);
    assertEquals(403, submit("login", login, false).statusCode());
    assertEquals(401, submit("login", login + "extra", true).statusCode());
    assertEquals(200, submit("login", login, true).statusCode());
    limited(submit("login", login, true), 30);
    assertEquals(200, submit("logout", "", true).statusCode());
  }
}
