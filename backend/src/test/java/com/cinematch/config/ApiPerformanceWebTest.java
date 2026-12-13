package com.cinematch.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:timing;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.admin.username=",
      "app.admin.password=",
      "app.catalog.import-file=",
      "app.performance.min-requests=2",
      "app.performance.slow-ms=60000",
      "app.recommender.train="
    })
class ApiPerformanceWebTest {
  @Autowired WebApplicationContext context;
  @Autowired FilterChainProxy security;

  private MockHttpSession session(String role) {
    var identity = SecurityContextHolder.createEmptyContext();
    identity.setAuthentication(
        UsernamePasswordAuthenticationToken.authenticated(
            "private-name", null, AuthorityUtils.createAuthorityList("ROLE_" + role)));
    var session = new MockHttpSession();
    session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, identity);
    return session;
  }

  @Test
  void protectedReportExcludesItselfAndContainsOnlyRouteTemplates() throws Exception {
    var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
    String endpoint = "/api/admin/performance";
    mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());
    mvc.perform(get(endpoint).session(session("USER"))).andExpect(status().isForbidden());
    var admin = session("ADMIN");
    mvc.perform(get("/api/movies/1").param("q", "private-query").session(admin))
        .andExpect(status().isOk());
    mvc.perform(get("/api/movies/99887766")).andExpect(status().isNotFound());
    mvc.perform(get("/api/no-such-template")).andExpect(status().isNotFound());

    var json = JsonMapper.builder().build();
    for (int i = 0; i < 2; i++) {
      var response =
          mvc.perform(get(endpoint).session(admin)).andExpect(status().isOk()).andReturn().getResponse();
      var report = json.readTree(response.getContentAsByteArray());
      Instant.parse(report.path("startedAt").asText());
      assertFalse(report.toString().contains("private-"));
      assertFalse(report.toString().contains("jdbc:"));
      var writes = report.path("observationWrites");
      assertEquals(2, writes.path("perAccount").asInt());
      assertEquals(100, writes.path("limitMs").asInt());
      assertTrue(writes.path("waits").path("p95Ms").isNumber());
      assertTrue(writes.path("timeouts").isNumber());
      var database = report.path("database");
      assertTrue(database.path("tracking").asBoolean());
      assertTrue(database.path("pool").path("maximum").asInt() > 0);
      assertTrue(database.path("acquisition").path("count").asLong() > 0);
      assertTrue(database.path("usage").path("count").asLong() > 0);
      assertTrue(database.path("transactions").path("p95Ms").isNumber());
      assertFalse(report.path("routes").toString().contains("99887766"));
      assertEquals(1, report.path("routes").size());
      var row = report.path("routes").get(0);
      assertEquals("GET", row.path("method").asText());
      assertEquals("/api/movies/{id}", row.path("path").asText());
      assertEquals(2, row.path("requests").asLong());
      assertEquals(1, row.path("failures").asLong());
      assertTrue(row.path("avgMs").isNumber());
      assertTrue(row.path("p95Ms").isNumber());
      assertTrue(row.path("maxMs").isNumber());
      var recent = report.path("recent");
      assertEquals(2, recent.path("thresholds").path("minRequests").asInt());
      assertEquals(1, recent.path("routes").size());
      var signal = recent.path("routes").get(0);
      assertEquals("/api/movies/{id}", signal.path("path").asText());
      assertEquals(2, signal.path("requests").asLong());
      assertEquals(0, signal.path("serverErrors").asLong());
      assertEquals("OK", signal.path("state").asText());
    }
  }
}
