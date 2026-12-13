package com.cinematch;

import static org.junit.jupiter.api.Assertions.*;

import com.cinematch.auth.AccountMapper;
import com.cinematch.auth.ProfileMapper;
import com.cinematch.auth.ProfileService;
import com.cinematch.collection.CollectionService;
import com.cinematch.config.SnapshotReads;
import com.cinematch.library.LibraryQueries;
import com.cinematch.library.LibraryService;
import com.cinematch.movie.Movie;
import com.cinematch.movie.MovieProfile;
import com.cinematch.movie.TopicController;
import com.cinematch.movie.RecommendationReader;
import com.cinematch.movie.RecommendationObservation.Experiment;
import com.cinematch.movie.RecommendationService.Pick;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:integration;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "app.recommender.data-directory=${java.io.tmpdir}/cinematch-model-tests",
      "app.admin.username=",
      "app.admin.password="
    })
class ApiIntegrationTest {
  @LocalServerPort int port;
  @Autowired AccountMapper accounts;
  @Autowired PasswordEncoder passwords;
  @Autowired com.cinematch.movie.RecommendationObservation observation;
  @Autowired com.cinematch.movie.ObservationRetention retention;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired com.cinematch.movie.CatalogCache catalogCache;
  HttpClient client;
  final JsonMapper json = JsonMapper.builder().build();

  @BeforeEach
  void setup() {
    client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
  }

  HttpResponse<String> send(String method, String path, Object body, boolean csrf)
      throws Exception {
    return send(method, path, body, csrf, null);
  }

  HttpResponse<String> send(String method, String path, Object body, boolean csrf, String version)
      throws Exception {
    var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path));
    if (version != null) builder.header("X-Review-Version", version);
    if (csrf)
      builder.header(
          "X-XSRF-TOKEN", read(send("GET", "/session", null, false)).path("csrfToken").asText());
    if (body instanceof String text) {
      builder
          .header("Content-Type", "application/x-www-form-urlencoded")
          .method(method, HttpRequest.BodyPublishers.ofString(text));
    } else if (body != null) {
      builder
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    } else builder.method(method, HttpRequest.BodyPublishers.noBody());
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  JsonNode read(HttpResponse<String> response) {
    return json.readTree(response.body());
  }

  void status(int expected, HttpResponse<String> response) {
    assertEquals(expected, response.statusCode(), response.body());
  }

  String newAccount(String role) {
    String name = "test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
    accounts.insert(name, "测试影迷", passwords.encode("Test-password-832!"), role);
    return name;
  }

  void login(String username) throws Exception {
    status(
        200,
        send("POST", "/auth/login", "username=" + username + "&password=Test-password-832!", true));
  }

  @Test
  void staleReviewCannotOverwriteDeleteOrChangeLibraryStatus() throws Exception {
    login(newAccount("USER"));
    String path = "/me/reviews/1";
    String version = "X-Review-Version";
    var empty = send("GET", path, null, false).headers().firstValue(version).orElseThrow();
    var draft = Map.of("stars", 3, "body", "  A🎬  ");
    var saved = send("PUT", path, draft, true, empty);
    status(200, saved);
    var first = read(saved).get("version").asText();
    assertNotEquals(empty, first);
    var current = send("GET", path, null, false);
    assertEquals(first, current.headers().firstValue(version).orElseThrow());
    assertEquals("A🎬", read(current).get("body").asText());
    var edited = send("PUT", path, Map.of("stars", 3, "body", "a🎬"), true, first);
    status(200, edited);
    String latest = read(edited).get("version").asText();
    assertNotEquals(first, latest);
    status(200, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), true));
    status(409, send("PUT", path, draft, true, first));
    status(409, send("DELETE", path, null, true, first));
    assertEquals("a🎬", read(send("GET", path, null, false)).get("body").asText());
    assertEquals("WATCHLIST", read(send("GET", "/me/library/state", null, false))
        .get("entries").get(0).get("status").asText());
    status(200, send("DELETE", path, null, true, latest));
    status(409, send("PUT", path, draft, true, latest));
    assertEquals(empty, send("GET", path, null, false).headers().firstValue(version).orElseThrow());
  }

  @Test
  void onlyOneFirstReviewCanUseTheEmptyVersion(@Autowired LibraryService service) throws Exception {
    String username = newAccount("USER");
    login(username);
    String empty = send("GET", "/me/reviews/1", null, false)
        .headers().firstValue("X-Review-Version").orElseThrow();
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var results = new ArrayList<Future<Integer>>();
      for (int stars : List.of(1, 5)) {
        results.add(pool.submit(() -> {
          start.await(5, TimeUnit.SECONDS);
          try {
            service.review(username, 1, stars, "", empty);
            return 200;
          } catch (ResponseStatusException ex) {
            return ex.getStatusCode().value();
          }
        }));
      }
      var codes = new ArrayList<Integer>();
      for (var result : results) codes.add(result.get(10, TimeUnit.SECONDS));
      Collections.sort(codes);
      assertEquals(List.of(200, 409), codes);
    }
  }

  @Test
  void conditionalUndoRejectsAnEntireStaleBatch() throws Exception {
    login(newAccount("USER"));
    String path = "/me/library/restore";
    var entries = List.of(Map.of("movieId", 1, "status", "WATCHED"),
        Map.of("movieId", 2, "status", "WATCHED"));
    var restore = Map.of("entries", entries, "expectedStatus", "REMOVE");
    status(400, send("PUT", path, Map.of("entries", entries, "expectedStatus", "UNKNOWN"), true));
    status(200, send("PUT", "/me/library/2", Map.of("status", "WATCHLIST"), true));
    status(409, send("PUT", path, restore, true));
    status(409, send("PUT", path, Map.of("entries", entries, "expectedStatus", "WATCHLIST"), true));
    var before = read(send("GET", "/me/library/state", null, false)).get("entries");
    assertEquals(1, before.size());
    assertEquals("WATCHLIST", before.get(0).get("status").asText());
    status(200, send("DELETE", "/me/library/2", null, true));
    status(200, send("PUT", path, restore, true));
    status(200, send("PUT", "/me/library/2", Map.of("status", "WATCHLIST"), true));
    var newer = Map.of("entries", List.of(Map.of("movieId", 1), Map.of("movieId", 2)),
        "expectedStatus", "WATCHED");
    status(409, send("PUT", path, newer, true));
    assertEquals(2, read(send("GET", "/me/library/state", null, false)).get("entries").size());
    status(200, send("PUT", "/me/library/2", Map.of("status", "WATCHED"), true));
    status(200, send("PUT", path, newer, true));
    assertTrue(read(send("GET", "/me/library/state", null, false)).get("entries").isEmpty());
  }

  @Test
  void publicReviewsDistinguishUnknownMoviesAndKeepTwentyWrittenReviews() throws Exception {
    String prefix = UUID.randomUUID().toString();
    status(404, send("GET", "/movies/99999999/reviews", null, false));
    jdbc.update("""
        INSERT INTO movies(title,original_title,release_year,genres,runtime,director,country,
                           synopsis,poster_url,backdrop_url)
        VALUES(?,'',2020,'剧情',90,'导演','中国','','','')
        """, prefix);
    long movie = jdbc.queryForObject("SELECT id FROM movies WHERE title=?", Long.class, prefix);
    String path = "/movies/" + movie + "/reviews";
    try {
      var empty = send("GET", path, null, false);
      status(200, empty);
      assertTrue(read(empty).isArray() && read(empty).isEmpty());
      for (int i = 0; i <= 21; i++) {
        String name = prefix + i;
        accounts.insert(name, "观众" + i, "fixture", "USER");
        jdbc.update("""
            INSERT INTO reviews(user_id,movie_id,stars,body,updated_at) VALUES(?,?,4,?,?)
            """, accounts.findId(name), movie, i == 0 ? "" : "短评" + i,
            i == 21 ? "2026-02-02 00:00:00" : "2026-02-01 00:00:00");
        if (i == 0) assertEquals("[]", send("GET", path, null, false).body());
      }
      var reviews = read(send("GET", path, null, false));
      assertEquals(20, reviews.size());
      for (int j = 0; j < 20; j++) {
        int author = j == 0 ? 21 : j;
        var review = reviews.get(j);
        assertEquals(3, review.size());
        assertEquals("观众" + author, review.path("displayName").asText());
        assertEquals("短评" + author, review.path("body").asText());
        assertEquals(4, review.path("stars").asInt());
      }
    } finally {
      jdbc.update("DELETE FROM movies WHERE id=?", movie);
      jdbc.update("DELETE FROM users WHERE username LIKE ?", prefix + "%");
    }
  }

  @Test
  void catalogSupportsRealFilteringPagingAndNotFound() throws Exception {
    var all = send("GET", "/movies?size=3", null, false);
    status(200, all);
    assertEquals(3, read(all).path("items").size());
    assertTrue(read(all).path("total").asInt() >= 18);
    var search = send("GET", "/movies?q=Interstellar", null, false);
    assertEquals(1, read(search).path("items").size());
    var filter =
        send(
            "GET",
            "/movies?genre=" + URLEncoder.encode("动画", java.nio.charset.StandardCharsets.UTF_8),
            null,
            false);
    for (var movie : read(filter).path("items"))
      assertTrue(movie.path("genres").asText().contains("动画"));
    status(404, send("GET", "/movies/99999999", null, false));
    status(400, send("GET", "/movies?page=0", null, false));
    status(400, send("GET", "/movies?sort=rating%3BDELETE", null, false));
  }

  @Test
  void csrfAndRoleChecksProtectWrites() throws Exception {
    status(401, send("GET", "/me/library", null, false));
    status(403, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), false));
    login(newAccount("USER"));
    status(403, send("GET", "/admin/stats", null, false));
    status(403, send("DELETE", "/admin/movies/1", null, true));
    status(403, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), false));
  }

  @Test
  void registrationHashesPasswordAndNeverReturnsIt() throws Exception {
    String name = "signup_" + System.nanoTime();
    var input = Map.of("username", name, "displayName", "新影迷", "password", "Test-password-832!");
    var response = send("POST", "/auth/register", input, true);
    status(201, response);
    assertFalse(response.body().contains("password"));
    assertTrue(
        passwords.matches("Test-password-832!", accounts.findByUsername(name).passwordHash()));
    status(409, send("POST", "/auth/register", input, true));
    status(
        400,
        send(
            "POST",
            "/auth/register",
            Map.of("username", "short", "displayName", "影迷", "password", "123"),
            true));
    login(name);
    assertEquals(
        name, read(send("GET", "/session", null, false)).path("user").path("username").asText());
    status(200, send("POST", "/auth/logout", null, true));
    status(401, send("GET", "/me/library", null, false));
  }

  @Test
  void missingAccountCannotReadOrChangePrivateDataWithAnOldSession() throws Exception {
    String name = newAccount("USER");
    login(name);
    assertEquals(1, jdbc.update("DELETE FROM users WHERE username=?", name));
    assertTrue(read(send("GET", "/session", null, false)).path("user").isNull());
    for (String path : List.of("/me/library/state", "/me/library/summary", "/me/library/page",
        "/me/library/page?page=2", "/me/reviews/1", "/me/profile", "/me/collections",
        "/me/collections/choices", "/me/collections/missing", "/me/collections/missing/export",
        "/me/feedback", "/me/feedback/page", "/me/recommendation-settings", "/me/recommendations/starters", "/recommendations/status"))
      status(401, send("GET", path, null, false));
    status(401, send("PUT", "/me/recommendation-settings", Map.of("enabled", false), true));
    status(401, send("DELETE", "/me/recommendation-history", null, true));
    status(401, send("PUT", "/me/feedback/1", null, true));
    status(401, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), true));
  }

  @Test
  void libraryIsIsolatedAndUpsertsAreIdempotent() throws Exception {
    login(newAccount("USER"));
    status(200, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), true));
    status(200, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), true));
    var own = read(send("GET", "/me/library", null, false));
    assertEquals(1, own.path("entries").size());
    status(400, send("PUT", "/me/library/1", Map.of("status", "INVALID"), true));
    status(400, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST", "userId", 99), true));
    status(404, send("PUT", "/me/library/99999999", Map.of("status", "WATCHLIST"), true));
    status(200, send("POST", "/auth/logout", null, true));
    login(newAccount("USER"));
    assertEquals(0, read(send("GET", "/me/library", null, false)).path("entries").size());
    status(200, send("DELETE", "/me/library/1", null, true));
  }

  @Test
  void ratingMarksWatchedAndRecommendationsExcludeInteractions() throws Exception {
    login(newAccount("USER"));
    status(400, send("PUT", "/me/reviews/1", Map.of("stars", 6, "body", ""), true));
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 5, "body", "爱与时间"), true));
    var own = read(send("GET", "/me/library", null, false));
    assertEquals("WATCHED", own.path("entries").get(0).path("status").asText());
    assertEquals(5, own.path("reviews").get(0).path("stars").asInt());
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 4, "body", "更新短评"), true));
    assertEquals(1, read(send("GET", "/me/library", null, false)).path("reviews").size());
    for (var pick : read(send("GET", "/recommendations", null, false)))
      assertNotEquals(1, pick.path("movie").path("id").asLong());
  }

  @Test
  void removingFromShelfDoesNotEraseRatingPreferences() throws Exception {
    login(newAccount("USER"));
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 5, "body", ""), true));
    status(200, send("DELETE", "/me/library/1", null, true));
    var result = read(send("GET", "/recommendations", null, false));
    assertTrue(result.toString().contains("因为你偏爱"));
    for (var pick : result) assertNotEquals(1, pick.path("movie").path("id").asLong());
  }

  @Test
  void publicRankingStillUsesFreshAccountStateAndDistinctObservationIds(
      @Autowired RecommendationReader reader) throws Exception {
    String name = newAccount("USER");
    long owner = accounts.findByUsername(name).id();
    login(name);
    String path = "/recommendations/page";
    var first = read(send("GET", path, null, false)).path("picks").get(0);
    var second = read(send("GET", path, null, false)).path("picks").get(0);
    long movie = first.path("movie").path("id").asLong();
    assertEquals(first.path("movie"), second.path("movie"));
    assertNotEquals(first.path("requestId").asText(), second.path("requestId").asText());
    observation.setting(name, false);
    assertTrue(read(send("GET", path, null, false)).path("picks").get(0).path("requestId").isNull());
    status(200, send("PUT", "/me/feedback/" + movie, null, true));
    assertEquals(Set.of(movie), reader.forRanking(name).hidden());
    for (var pick : read(send("GET", path, null, false)).path("picks"))
      assertNotEquals(movie, pick.path("movie").path("id").asLong());
    status(200, send("DELETE", "/me/feedback/" + movie, null, true));
    assertEquals(movie, read(send("GET", path, null, false))
        .path("picks").get(0).path("movie").path("id").asLong());
    status(200, send("PUT", "/me/profile",
        Map.of("displayName", "测试", "bio", "", "preferredGenres", List.of("科幻")), true));
    var inputs = reader.forRanking(name);
    assertEquals("科幻", inputs.preferences().preferredGenres());
    assertFalse(inputs.preferences().tracking());
    assertTrue(inputs.hidden().isEmpty());
    assertEquals(2, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_runs WHERE user_id=?", Integer.class, owner));
  }

  @Test
  void personalReadsDoNotMixTablesFromBeforeAndAfterAnotherCommit(
      @Autowired SnapshotReads snapshots,
      @Autowired PlatformTransactionManager transactions,
      @Autowired LibraryService library,
      @Autowired LibraryQueries queries,
      @Autowired RecommendationReader reader) {
    String username = newAccount("USER");
    long user = accounts.findByUsername(username).id();
    var writer = new TransactionTemplate(transactions);
    writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    snapshots.read(() -> {
      assertEquals(0, jdbc.queryForObject(
          "SELECT COUNT(*) FROM reviews WHERE user_id=?", Integer.class, user));
      // Commit on another connection after the first read and before accessing library_entries.
      writer.executeWithoutResult(tx -> library.review(user, 1, 5, "只在完整片单显示"));
      assertTrue(queries.state(username).entries().isEmpty());
      assertTrue(reader.forStatus(username).movies().isEmpty());
      return null;
    });
    var updated = reader.forRanking(username);
    assertEquals(1, updated.entries().size());
    assertEquals(1, updated.evidence().reviews().size());
    assertEquals("", updated.evidence().reviews().getFirst().body());
    assertEquals(List.of(1L), updated.history().stream().map(MovieProfile::id).toList());
  }

  private static MovieProfile.Saved savedProfile(Movie m) {
    return new MovieProfile.Saved(m.id(), m.title(), m.releaseYear(), m.genres(), m.director(),
        m.country(), m.sourceUrl());
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void unlistedReviewKeepsItsModelIdentityAndFullLibraryDetails(
      @Autowired com.cinematch.library.LibraryMapper library,
      @Autowired RecommendationReader reader) {
    String username = newAccount("USER");
    long owner = accounts.findByUsername(username).id();
    library.review(owner, 1, 4, "仅保留评分和短评");
    jdbc.update("""
        UPDATE movies SET listed=FALSE, title='重映版', release_year=2024, genres='动画,科幻',
            director='导演甲', country='中国', source_url='source/updated', synopsis='完整简介'
        WHERE id=1
        """);
    var expected = new MovieProfile.Saved(1, "重映版", 2024, "动画,科幻", "导演甲", "中国", "source/updated");
    var ranking = reader.forRanking(username);
    assertTrue(ranking.entries().isEmpty());
    assertEquals(List.of(expected), ranking.history());
    assertEquals(ranking.history(), reader.forStatus(username).movies());
    assertEquals("", ranking.evidence().reviews().getFirst().body());
    var full = library.preferenceMovies(owner).getFirst();
    assertEquals(expected, savedProfile(full));
    assertEquals("完整简介", full.synopsis());
    assertEquals("仅保留评分和短评", library.reviews(owner).getFirst().body());
  }

  @Test
  void combinedSignalsMatchSeparateReadsWithTiesAndOverlaps(
      @Autowired RecommendationReader reader,
      @Autowired com.cinematch.movie.MovieMapper movies,
      @Autowired com.cinematch.library.LibraryMapper library) {
    String username = newAccount("USER");
    long owner = accounts.findByUsername(username).id();
    long other = accounts.findByUsername(newAccount("USER")).id();
    for (long id : List.of(owner, other)) {
      for (int movie = 1; movie <= 18; movie++) {
        if (movie % 3 != 0) library.save(id, movie, movie % 2 == 0 ? "WATCHLIST" : "WATCHED");
        if (movie % 4 != 0) library.review(id, movie, movie % 5 + 1, "不应读取的短评");
        if (movie % 2 != 0)
          jdbc.update("INSERT INTO recommendation_feedback(user_id,movie_id) VALUES(?,?)", id, movie);
      }
    }
    // Ties, distinct update orders, and the same film in all three branches.
    jdbc.update("UPDATE library_entries SET updated_at='2025-01-01 00:00:00' WHERE user_id=?", owner);
    jdbc.update("UPDATE reviews SET updated_at='2025-01-02 00:00:00' WHERE user_id=?", owner);
    jdbc.update("UPDATE library_entries SET updated_at='2025-01-03 00:00:00' WHERE user_id=? AND movie_id=2", owner);
    jdbc.update("UPDATE reviews SET updated_at='2025-01-04 00:00:00' WHERE user_id=? AND movie_id=1", owner);
    observation.setting(username, false);
    jdbc.update("UPDATE user_profiles SET preferred_genres='动画,剧情' WHERE user_id=?", owner);
    var inputs = reader.forRanking(username);
    assertEquals(library.entries(owner), inputs.entries());
    assertEquals(library.ratingSummaries(owner), inputs.evidence().reviews());
    // Compare all record fields against the independent detail query. Only 12 has neither signal.
    var expected = java.util.stream.LongStream.rangeClosed(1, 18)
        .filter(id -> id % 3 != 0 || id % 4 != 0)
        .mapToObj(movies::find).toList();
    assertEquals(expected, library.preferenceMovies(owner));
    assertEquals(expected.stream().map(ApiIntegrationTest::savedProfile).toList(), inputs.history());
    assertEquals(Set.of(1L, 3L, 5L, 7L, 9L, 11L, 13L, 15L, 17L), inputs.hidden());
    assertEquals("动画,剧情", inputs.preferences().preferredGenres());
    assertFalse(inputs.preferences().tracking());
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void longHistoryRetainsIndependentListOrdersAndEverySignal(
      @Autowired ProfileMapper profiles,
      @Autowired RecommendationReader reader,
      @Autowired com.cinematch.library.LibraryMapper library) {
    int count = 513;
    jdbc.batchUpdate("""
        INSERT INTO movies(title,original_title,release_year,genres,runtime,director,country,
                           synopsis,poster_url,backdrop_url)
        VALUES(?,'',2020,'剧情',90,'导演','中国','','','')
        """, java.util.stream.IntStream.rangeClosed(1, count)
            .mapToObj(i -> new Object[] {"历史电影" + i}).toList());
    record Size(int entries, int ratings) {}
    for (var size : List.of(new Size(count, 371), new Size(0, count), new Size(count, 0))) {
      String username = newAccount("USER");
      long user = accounts.findByUsername(username).id();
      jdbc.update("""
          INSERT INTO library_entries(user_id, movie_id, status, updated_at)
          SELECT ?, id, 'WATCHLIST', '2026-01-01 00:00:00' FROM movies ORDER BY id LIMIT ?
          """, user, size.entries());
      jdbc.update("""
          INSERT INTO reviews(user_id, movie_id, stars, body, updated_at)
          SELECT ?, id, 3, '保留在片单', '2026-01-01 00:00:00' FROM movies ORDER BY id LIMIT ?
          """, user, size.ratings());
      jdbc.update("UPDATE reviews SET updated_at='2026-01-02 00:00:00' WHERE user_id=? AND movie_id=1", user);
      if (size.entries() > 0) {
        profiles.save(user, "", "剧情");
        observation.setting(username, false);
        jdbc.update("INSERT INTO recommendation_feedback(user_id,movie_id) VALUES(?,1)", user);
      }

      var inputs = reader.forRanking(username);
      assertEquals(size.entries(), inputs.entries().size());
      assertEquals(size.ratings(), inputs.evidence().reviews().size());
      assertEquals(library.entries(user), inputs.entries());
      assertEquals(library.ratingSummaries(user), inputs.evidence().reviews());
      assertEquals(Math.max(size.entries(), size.ratings()), inputs.history().size());
      assertEquals(size.entries() > 0 ? Set.of(1L) : Set.of(), inputs.hidden());
      assertEquals(size.entries() > 0 ? new ProfileMapper.Preferences("剧情", false)
          : new ProfileMapper.Preferences("", true), inputs.preferences());
    }
  }

  @Test
  void historyAndStartersUseDistinctAccountScopedSets(@Autowired LibraryService library,
      @Autowired RecommendationReader reader) {
    String username = newAccount("USER");
    long owner = accounts.findByUsername(username).id();
    String otherName = newAccount("USER");
    long other = accounts.findByUsername(otherName).id();
    assertTrue(reader.starterExclusions(username).isEmpty());
    library.review(other, 5, 2, "");
    library.save(owner, 4, "WATCHLIST");
    library.review(owner, 2, 5, "保留评分");
    library.remove(owner, 2);
    library.review(owner, 1, 3, "片单和评分重叠");
    jdbc.update("INSERT INTO recommendation_feedback(user_id,movie_id) VALUES(?,1),(?,3),(?,6)",
        owner, owner, other);
    var inputs = reader.forRanking(username);
    assertEquals(List.of(1L, 2L, 4L), inputs.history().stream().map(MovieProfile::id).toList());
    assertEquals(library.snapshot(owner).movies().stream().map(ApiIntegrationTest::savedProfile).toList(),
        inputs.history());
    var status = reader.forStatus(username);
    assertEquals(inputs.history(), status.movies());
    assertEquals(Set.copyOf(inputs.evidence().reviews()), Set.copyOf(status.reviews()));
    assertEquals(Set.of(1L, 3L), inputs.hidden());
    assertEquals(Set.of(1L, 2L, 3L), reader.starterExclusions(username));
    assertEquals(Set.of(5L, 6L), reader.starterExclusions(otherName));
  }

  @Test
  void keywordPagingHasExactTotalsForTiesEmptyPagesAndCombinedFilters() throws Exception {
    String byName = "/movies?q=iNtErStElLaR&yearFrom=2014&yearTo=2014&maxRuntime=180";
    var only = read(send("GET", byName, null, false));
    assertEquals(1, only.path("total").asLong());
    assertEquals("星际穿越", only.path("items").get(0).path("title").asText());
    var beyond = read(send("GET", byName + "&page=99", null, false));
    assertTrue(beyond.path("items").isEmpty());
    assertEquals(1, beyond.path("total").asLong());
    assertEquals(99, beyond.path("page").asInt());
    assertEquals(0, read(send("GET", byName + "&genre=" +
        URLEncoder.encode("儿童", java.nio.charset.StandardCharsets.UTF_8), null, false))
            .path("total").asLong());
    for (var sort : List.of("rating", "popular", "recent")) {
      // The original LIKE search accepts wildcards. Match the corresponding unfiltered order.
      var plain = read(send("GET", "/movies?size=5&page=2&sort=" + sort, null, false));
      assertEquals(5, plain.path("items").size());
      assertEquals(plain, read(send("GET", "/movies?q=%25&size=5&page=2&sort=" + sort, null, false)));
    }
  }

  @Test
  void adminCanCreateEditAndDeleteMovies() throws Exception {
    status(401, send("GET", "/admin/movies/unlisted", null, false));
    login(newAccount("USER"));
    status(403, send("GET", "/admin/movies/unlisted", null, false));
    status(403, send("PUT", "/admin/movies/1/visibility", Map.of("listed", false), true));
    login(newAccount("ADMIN"));
    status(200, send("GET", "/admin/stats", null, false));
    Map<String, Object> input = new LinkedHashMap<>();
    input.put("title", "集成测试电影");
    input.put("originalTitle", "Integration Movie");
    input.put("releaseYear", 2026);
    input.put("genres", "剧情");
    input.put("runtime", 90);
    input.put("rating", 8.0);
    input.put("ratingCount", 10);
    input.put("director", "Test Director");
    input.put("country", "中国");
    input.put("synopsis", "一个测试故事。");
    input.put("posterUrl", "/images/placeholder.svg");
    input.put("backdropUrl", "/images/placeholder.svg");
    input.put("featured", false);
    catalogCache.candidates();
    String lookup = "?q=Integration%20Movie";
    assertEquals(0, read(send("GET", "/movies" + lookup, null, false)).path("total").asInt());
    status(201, send("POST", "/admin/movies", input, true));
    long id =
        read(send("GET", "/movies?q=Integration%20Movie", null, false))
            .path("items")
            .get(0)
            .path("id")
            .asLong();
    assertTrue(catalogCache.candidates().stream().anyMatch(m -> m.id() == id));
    input.put("title", "更新的电影");
    status(200, send("PUT", "/admin/movies/" + id, input, true));
    assertEquals("更新的电影", read(send("GET", "/movies/" + id, null, false)).path("title").asText());
    assertEquals("更新的电影",
        read(send("GET", "/movies" + lookup, null, false)).path("items").get(0).path("title").asText());
    assertTrue(
        catalogCache.candidates().stream()
            .anyMatch(m -> m.id() == id && m.title().equals("更新的电影")));
    String visibility = "/admin/movies/" + id + "/visibility";
    status(403, send("PUT", visibility, Map.of("listed", false), false));
    status(400, send("PUT", visibility, Map.of(), true));
    status(200, send("PUT", visibility, Map.of("listed", false), true));
    assertFalse(catalogCache.candidates().stream().anyMatch(m -> m.id() == id));
    assertEquals(0, read(send("GET", "/movies" + lookup, null, false)).path("total").asInt());
    var hidden = read(send("GET", "/admin/movies/unlisted" + lookup, null, false));
    assertEquals(1, hidden.path("total").asInt());
    assertEquals(id, hidden.path("items").get(0).path("id").asLong());
    status(200, send("GET", "/movies/" + id, null, false));
    status(200, send("PUT", visibility, Map.of("listed", true), true));
    assertEquals(1, read(send("GET", "/movies" + lookup, null, false)).path("total").asInt());
    assertTrue(catalogCache.candidates().stream().anyMatch(m -> m.id() == id));
    status(200, send("DELETE", "/admin/movies/" + id, null, true));
    assertEquals(0, read(send("GET", "/movies" + lookup, null, false)).path("total").asInt());
    assertFalse(catalogCache.candidates().stream().anyMatch(m -> m.id() == id));
    status(404, send("GET", "/movies/" + id, null, false));
  }

  @Test
  void personalProfileIsValidatedPrivateAndCannotChangeRole() throws Exception {
    status(401, send("GET", "/me/profile", null, false));
    String first = newAccount("USER");
    login(first);
    var profile =
        Map.of("displayName", "  新昵称  ", "bio", " 科幻与生活 ", "preferredGenres", List.of("科幻", "动画"));
    status(403, send("PUT", "/me/profile", profile, false));
    status(200, send("PUT", "/me/profile", profile, true));
    var own = read(send("GET", "/me/profile", null, false));
    assertEquals("新昵称", own.path("displayName").asText());
    assertEquals("科幻,动画", own.path("preferredGenres").asText());
    assertFalse(own.toString().contains("password"));
    status(
        400,
        send(
            "PUT",
            "/me/profile",
            Map.of("displayName", "x", "bio", "", "preferredGenres", List.of("invalid")),
            true));
    status(
        400,
        send(
            "PUT",
            "/me/profile",
            Map.of("displayName", "x", "bio", "", "preferredGenres", List.of(), "role", "ADMIN"),
            true));
    login(newAccount("USER"));
    assertEquals("", read(send("GET", "/me/profile", null, false)).path("bio").asText());
    login(first);
    assertEquals(
        "新昵称",
        read(send("GET", "/session", null, false)).path("user").path("displayName").asText());
  }

  @Test
  void batchShelfUpdatesAreAtomicBoundedAndPrivate() throws Exception {
    String first = newAccount("USER");
    login(first);
    status(
        404,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", List.of(1, 99999999), "action", "WATCHED"),
            true));
    assertEquals(0, read(send("GET", "/me/library", null, false)).path("entries").size());
    status(
        400,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", Collections.nCopies(101, 1), "action", "WATCHED"),
            true));
    status(
        400,
        send("PUT", "/me/library/batch", Map.of("movieIds", List.of(), "action", "WATCHED"), true));
    status(
        200,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", List.of(1, 2, 1), "action", "WATCHED"),
            true));
    assertEquals(2, read(send("GET", "/me/library", null, false)).path("entries").size());
    status(
        200,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", List.of(1, 2), "action", "WATCHLIST"),
            true));
    for (var entry : read(send("GET", "/me/library", null, false)).path("entries"))
      assertEquals("WATCHLIST", entry.path("status").asText());
    login(newAccount("USER"));
    status(
        200,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", List.of(1, 2), "action", "REMOVE"),
            true));
    login(first);
    assertEquals(2, read(send("GET", "/me/library", null, false)).path("entries").size());
  }

  @Test
  void reviewArchiveSurvivesShelfRemovalAndDeletionKeepsWatchedStatus() throws Exception {
    login(newAccount("USER"));
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 5, "body", "保留这段感受"), true));
    status(
        200,
        send("PUT", "/me/library/batch", Map.of("movieIds", List.of(1), "action", "REMOVE"), true));
    var archive = read(send("GET", "/me/library", null, false));
    assertEquals(0, archive.path("entries").size());
    assertEquals(1, archive.path("movies").size());
    assertEquals(1, archive.path("reviews").size());
    status(200, send("PUT", "/me/library/1", Map.of("status", "WATCHED"), true));
    status(200, send("DELETE", "/me/reviews/1", null, true));
    var after = read(send("GET", "/me/library", null, false));
    assertEquals(0, after.path("reviews").size());
    assertEquals("WATCHED", after.path("entries").get(0).path("status").asText());
  }

  @Test
  void hiddenMoviePagesMatchFullOrderAndUseOnlyIdAndTitle(
      @Autowired com.cinematch.movie.ObservationWriteLimiter writes) throws Exception {
    String name = newAccount("USER");
    login(name);
    String path = "/me/feedback/page";
    assertEquals(0, read(send("GET", path, null, false)).path("total").asLong());
    status(400, send("GET", path + "?page=0", null, false));
    status(400, send("GET", path + "?size=49", null, false));
    status(404, send("PUT", "/me/feedback/99999999", null, true));
    long before = writes.snapshot().immediate();
    status(200, send("PUT", "/me/feedback/1?requestId=" + UUID.randomUUID(), null, true));
    assertEquals(before + 1, writes.snapshot().immediate());
    for (int i = 2; i <= 7; i++) status(200, send("PUT", "/me/feedback/" + i, null, true));
    var all = read(send("GET", "/me/feedback", null, false));
    assertEquals(7, all.size());
    for (int page : List.of(1, 2, 10000)) {
      var result = read(send("GET", path + "?page=" + page, null, false));
      assertEquals(7, result.path("total").asLong());
      var rows = result.path("items");
      assertEquals(page == 1 ? 5 : page == 2 ? 2 : 0, rows.size());
      for (int i = 0; i < rows.size(); i++) {
        assertEquals(2, rows.get(i).size());
        var movie = all.get((page - 1) * 5 + i);
        assertEquals(movie.path("title"), rows.get(i).path("title"));
        assertEquals(movie.path("id"), rows.get(i).path("id"));
      }
    }
    login(newAccount("USER"));
    assertEquals(0, read(send("GET", path, null, false)).path("total").asLong());
  }

  @Test
  void emptyRecommendationsDoNotEnterTheWriteQueue(
      @Autowired com.cinematch.movie.ObservationWriteLimiter writes) throws Exception {
    String name = newAccount("USER");
    login(name);
    jdbc.update("INSERT INTO recommendation_feedback(user_id,movie_id) SELECT ?,id FROM movies",
        accounts.findId(name));
    var before = writes.snapshot();
    var response = send("GET", "/recommendations/page", null, false);
    status(200, response);
    assertEquals(0, read(response).path("picks").size());
    assertEquals(before, writes.snapshot());
  }

  @Test
  void recommendationFeedbackIsRestorableAndScopedToCurrentUser() throws Exception {
    String first = newAccount("USER");
    login(first);
    long id =
        read(send("GET", "/recommendations", null, false)).get(0).path("movie").path("id").asLong();
    status(200, send("PUT", "/me/feedback/" + id, null, true));
    status(200, send("PUT", "/me/feedback/" + id, null, true));
    assertEquals(1, read(send("GET", "/me/feedback", null, false)).size());
    for (var pick : read(send("GET", "/recommendations", null, false)))
      assertNotEquals(id, pick.path("movie").path("id").asLong());
    login(newAccount("USER"));
    assertEquals(0, read(send("GET", "/me/feedback", null, false)).size());
    status(200, send("DELETE", "/me/feedback/" + id, null, true));
    login(first);
    assertEquals(1, read(send("GET", "/me/feedback", null, false)).size());
    status(200, send("DELETE", "/me/feedback/" + id, null, true));
    assertEquals(0, read(send("GET", "/me/feedback", null, false)).size());
  }

  @Test
  void discoveryFiltersWorkForGuestsAndBatchesNeverRepeat() throws Exception {
    var response =
        send(
            "GET",
            "/recommendations?mode=explore&maxRuntime=120&genres="
                + URLEncoder.encode("动画", java.nio.charset.StandardCharsets.UTF_8),
            null,
            false);
    status(200, response);
    var filtered = read(response);
    assertFalse(filtered.isEmpty());
    for (var pick : filtered) {
      assertTrue(pick.path("movie").path("genres").asText().contains("动画"));
      assertTrue(pick.path("movie").path("runtime").asInt() > 0);
      assertTrue(pick.path("movie").path("runtime").asInt() <= 120);
      assertTrue(pick.path("exploration").isBoolean());
    }
    var first = read(send("GET", "/recommendations", null, false));
    Set<Long> ids = new HashSet<>();
    for (var pick : first) ids.add(pick.path("movie").path("id").asLong());
    String excluded = String.join(",", ids.stream().map(String::valueOf).toList());
    var second = read(send("GET", "/recommendations?exclude=" + excluded, null, false));
    assertFalse(second.isEmpty());
    for (var pick : second) assertFalse(ids.contains(pick.path("movie").path("id").asLong()));
    // Browsing another batch is temporary: it must not write permanent feedback.
    login(newAccount("USER"));
    status(200, send("GET", "/recommendations?exclude=" + excluded, null, false));
    assertEquals(0, read(send("GET", "/me/feedback", null, false)).size());
  }

  @Test
  void recommendationPageCombinesExistingResponsesAndRecordsOneRun() throws Exception {
    var guest = read(send("GET", "/recommendations/page?mode=explore", null, false));
    assertEquals(read(send("GET", "/recommendations?mode=explore", null, false)), guest.path("picks"));
    assertEquals(read(send("GET", "/recommendations/status", null, false)), guest.path("status"));
    status(400, send("GET", "/recommendations/page?mode=invalid", null, false));

    String username = newAccount("USER");
    login(username);
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 4, "body", "完整短评"), true));
    var page = read(send("GET", "/recommendations/page?exclude=2", null, false));
    assertEquals(read(send("GET", "/recommendations/status", null, false)), page.path("status"));
    assertFalse(page.path("status").path("tasteGenres").isEmpty());
    assertFalse(page.path("picks").isEmpty());
    String run = page.path("picks").get(0).path("requestId").asText();
    for (var pick : page.path("picks")) {
      assertTrue(pick.path("movie").path("id").asLong() > 2);
      assertEquals(run, pick.path("requestId").asText());
    }
    assertEquals(
        List.of(run),
        jdbc.queryForList(
            "SELECT id FROM recommendation_runs WHERE user_id=?", String.class,
            accounts.findByUsername(username).id()));
  }

  @Test
  void discoveryRejectsInvalidAndOversizedParameters() throws Exception {
    for (String query :
        List.of(
            "mode=random",
            "maxRuntime=-1",
            "maxRuntime=121",
            "maxRuntime=bad",
            "genres=invalid",
            "exclude=0",
            "exclude=-1",
            "exclude=1,",
            "exclude=abc",
            "exclude=9223372036854775808",
            "exclude=" + String.join(",", Collections.nCopies(121, "1")),
            "genres=" + URLEncoder.encode("剧情,动画,科幻,爱情", java.nio.charset.StandardCharsets.UTF_8)))
      status(400, send("GET", "/recommendations?" + query, null, false));
  }

  @Test
  void concurrentMetadataEditsMergeIndependentFieldsAndRejectOverlaps(
      @Autowired CollectionService service) throws Exception {
    String username = newAccount("USER");
    long user = accounts.findId(username);
    String id = service.create(username, "原名", "", List.of(1L)).id();
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var rename = pool.submit(() -> {
        start.await(5, TimeUnit.SECONDS);
        return service.details(user, id, "新名", "", "原名", "");
      });
      var describe = pool.submit(() -> {
        start.await(5, TimeUnit.SECONDS);
        return service.details(user, id, "原名", "介绍", "原名", "");
      });
      rename.get(10, TimeUnit.SECONDS);
      describe.get(10, TimeUnit.SECONDS);
    }
    var saved = service.page(username, id, 1, 5).collection();
    assertEquals("新名", saved.name());
    assertEquals("介绍", saved.description());
    login(username);
    String path = "/me/collections/" + id + "/details";
    status(409, send("PUT", path, Map.of("name", "冲突", "description", "不应保存",
        "previousName", "原名", "previousDescription", "介绍"), true));
    status(400, send("PUT", path, Map.of("name", "无效", "description", "",
        "previousName", "原名"), true));
    assertEquals(saved, service.page(username, id, 1, 5).collection());
    // An identical retry is safe even when the previous response was lost.
    assertEquals(saved, service.details(user, id, "新名", "介绍", "原名", ""));
    login(newAccount("USER"));
    status(404, send("PUT", path, Map.of("name", "冲突", "description", "",
        "previousName", "原名", "previousDescription", ""), true));
  }

  @Test
  void simultaneousProfileEditsPreserveIndependentFields(@Autowired ProfileService service)
      throws Exception {
    String username = newAccount("USER");
    var original = new ProfileService.Original("测试影迷", "", "");
    var start = new CyclicBarrier(2);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = pool.submit(() -> {
        start.await(5, TimeUnit.SECONDS);
        return service.save(username, "新昵称", "", List.of(), original);
      });
      var second = pool.submit(() -> {
        start.await(5, TimeUnit.SECONDS);
        return service.save(username, "测试影迷", " 新简介 ", List.of("动画", "动画"), original);
      });
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }
    var saved = service.get(username);
    assertEquals("新昵称", saved.displayName());
    assertEquals("新简介", saved.bio());
    assertEquals("动画", saved.preferredGenres());
    assertEquals(saved, service.save(username, "新昵称", "", List.of(), original));
  }

  @Test
  void staleProfileEditsAreAtomicAndDoNotChangeTracking() throws Exception {
    String username = newAccount("USER");
    login(username);
    String path = "/me/profile";
    var original = Map.of("displayName", "测试影迷", "bio", "", "preferredGenres", "");
    var unchanged = Map.of("displayName", "测试影迷", "bio", "", "preferredGenres", List.of(),
        "previous", original);
    status(200, send("PUT", path, unchanged, true));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles WHERE user_id=?",
        Integer.class, accounts.findId(username)));
    status(200, send("PUT", "/me/recommendation-settings", Map.of("enabled", false), true));
    status(200, send("PUT", path, Map.of("displayName", "测试影迷", "bio", "ABC",
        "preferredGenres", List.of("科幻"), "previous", original), true));
    var saved = read(send("GET", path, null, false));
    assertFalse(saved.get("recommendationTracking").asBoolean());
    for (var update : List.of(
        Map.of("displayName", "不应保存", "bio", "abc", "preferredGenres", List.of(),
            "previous", original),
        Map.of("displayName", "不应保存", "bio", "", "preferredGenres", List.of("动画"),
            "previous", original))) {
      status(409, send("PUT", path, update, true));
      assertEquals(saved, read(send("GET", path, null, false)));
    }
    status(400, send("PUT", path, Map.of("displayName", "不应保存", "bio", "",
        "preferredGenres", List.of(), "previous", Map.of("bio", "ABC")), true));
    var renamed = send("PUT", path, Map.of("displayName", "新昵称", "bio", "",
        "preferredGenres", List.of(), "previous", original), true);
    status(200, renamed);
    assertEquals("新昵称", read(renamed).get("displayName").asText());
    assertEquals("ABC", read(renamed).get("bio").asText());
    assertEquals("科幻", read(renamed).get("preferredGenres").asText());
    assertFalse(read(renamed).get("recommendationTracking").asBoolean());
    assertEquals(read(renamed), read(send("GET", path, null, false)));
  }

  @Test
  void profileReportsTrackingWithoutAllowingProfileWritesToChangeIt() throws Exception {
    login(newAccount("USER"));
    String path = "/me/profile";
    assertTrue(read(send("GET", path, null, false)).get("recommendationTracking").asBoolean());
    status(200, send("PUT", "/me/recommendation-settings", Map.of("enabled", false), true));
    assertFalse(read(send("GET", path, null, false)).get("recommendationTracking").asBoolean());
    var input = Map.of("displayName", "新昵称", "bio", "", "preferredGenres", List.of());
    assertFalse(read(send("PUT", path, input, true)).get("recommendationTracking").asBoolean());
    status(400, send("PUT", path, Map.of("displayName", "新昵称", "bio", "",
        "preferredGenres", List.of(), "recommendationTracking", true), true));
    assertFalse(read(send("GET", "/me/recommendation-settings", null, false)).get("enabled").asBoolean());
  }

  @Test
  void concurrentEditsPreserveTheFirstNoteAndIdenticalRetriesAreNoOps(
      @Autowired CollectionService service) throws Exception {
    String username = newAccount("USER");
    long user = accounts.findId(username);
    String id = service.create(username, "并发备注", "", List.of(1L)).id();
    var start = new CyclicBarrier(2);
    Callable<String> edit = () -> {
      start.await(5, TimeUnit.SECONDS);
      try {
        return service.note(user, id, 1L, UUID.randomUUID().toString(), "");
      } catch (ResponseStatusException e) {
        assertEquals(HttpStatus.CONFLICT, e.getStatusCode());
        return null;
      }
    };
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = pool.submit(edit);
      var second = pool.submit(edit);
      String one = first.get(10, TimeUnit.SECONDS);
      String two = second.get(10, TimeUnit.SECONDS);
      assertNotEquals(one == null, two == null);
      String saved = one == null ? two : one;
      assertEquals(saved, service.export(username, id).items().getFirst().note());
      assertEquals(saved, service.note(user, id, 1, saved, ""));
    }
  }

  @Test
  void createAndFillIsAtomicAndOnlyOneWriterCanClaimLastSlot(
      @Autowired CollectionService service) throws Exception {
    String username = newAccount("USER");
    assertThrows(ResponseStatusException.class,
        () -> service.create(username, "不应残留", "", List.of(1L, 9999999L)));
    assertTrue(service.choices(username).isEmpty());
    for (int i = 0; i < 49; i++) service.create(username, "片单" + i, "", List.of());
    var start = new CyclicBarrier(2);
    Callable<Boolean> create = () -> {
      start.await(5, TimeUnit.SECONDS);
      try {
        var shelf = service.create(username, "最后一张", "", List.of(3L, 1L, 3L));
        assertEquals(2, shelf.movieCount());
        return true;
      } catch (ResponseStatusException e) {
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
        return false;
      }
    };
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var one = pool.submit(create);
      var two = pool.submit(create);
      assertNotEquals(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
    }
    var choices = service.choices(username);
    assertEquals(50, choices.size());
    assertEquals(choices, service.list(username).stream()
        .map(s -> new CollectionService.Choice(s.id(), s.name())).toList());
  }

  @Test
  void collectionPickerCreatesOneCompletePrivateShelfOrNothing() throws Exception {
    login(newAccount("USER"));
    String root = "/me/collections";
    String create = root + "/with-movies";
    String choices = root + "/choices";
    var data = Map.of("name", " 重看 ", "movieIds", List.of(3, 1, 3, 2));
    status(403, send("POST", create, data, false));
    for (var ids : List.of(List.of(), List.of(0), Collections.nCopies(101, 1)))
      status(400, send("POST", create, Map.of("name", "重看", "movieIds", ids), true));
    status(404, send("POST", create, Map.of("name", "重看", "movieIds", List.of(1, 99999999)), true));
    assertEquals("[]", send("GET", choices, null, false).body());
    var response = send("POST", create, data, true);
    status(201, response);
    var shelf = read(response);
    assertEquals(3, shelf.path("movieCount").asInt());
    var list = read(send("GET", choices, null, false));
    assertEquals(1, list.size());
    assertEquals(2, list.get(0).size());
    assertEquals(shelf.path("id"), list.get(0).path("id"));
    assertEquals("重看", list.get(0).path("name").asText());
    var items = read(send("GET", root + "/" + shelf.path("id").asText(), null, false)).path("items");
    assertEquals(List.of(3, 1, 2), items.values().stream()
        .map(row -> row.path("movie").path("id").asInt()).toList());
    login(newAccount("USER"));
    assertEquals("[]", send("GET", choices, null, false).body());
  }

  @Test
  void namedCollectionsArePrivateAtomicOrderedAndExportable() throws Exception {
    String owner = newAccount("USER");
    login(owner);
    status(403, send("POST", "/me/collections", Map.of("name", "周末", "description", ""), false));
    var created =
        send(
            "POST", "/me/collections", Map.of("name", " 周末电影 ", "description", " 给周末留两个小时 "), true);
    status(201, created);
    String id = read(created).path("id").asText();
    String path = "/me/collections/" + id;
    var empty = read(send("GET", path, null, false));
    assertEquals(0, empty.path("total").asInt());
    assertEquals("/images/placeholder.svg", empty.path("collection").path("coverUrl").asText());
    status(200, send("POST", path + "/movies", Map.of("movieIds", List.of(1, 2, 1)), true));
    status(404, send("POST", path + "/movies", Map.of("movieIds", List.of(3, 99999999)), true));
    var detail = read(send("GET", path + "?size=1", null, false));
    assertEquals(2, detail.path("total").asInt());
    assertEquals(1, detail.path("items").size());
    assertEquals("周末电影", detail.path("collection").path("name").asText());
    var overflow = read(send("GET", path + "?page=10000", null, false));
    assertEquals(2, overflow.path("total").asLong());
    assertEquals(0, overflow.path("items").size());
    assertEquals(detail.path("collection"), overflow.path("collection"));
    status(400, send("PUT", path + "/cover", Map.of("movieId", 3), true));
    var cover = read(send("PUT", path + "/cover", Map.of("movieId", 1), true));
    assertEquals(1, cover.path("coverMovieId").asLong());
    assertEquals("周末电影", cover.path("name").asText());
    var info = Map.of("name", " 重看 ", "description", "保留封面");
    var edited = read(send("PUT", path + "/details", info, true));
    assertEquals("重看", edited.path("name").asText());
    assertEquals(1, edited.path("coverMovieId").asLong());
    status(
        400, send("PUT", path, Map.of("name", "周末电影", "description", "", "coverMovieId", 3), true));
    status(
        200, send("PUT", path, Map.of("name", "周末电影", "description", "", "coverMovieId", 2), true));
    String notePath = path + "/movies/2";
    assertEquals("ABC", read(send("PUT", notePath,
        Map.of("note", " ABC ", "previousNote", ""), true)).path("note").asText());
    status(409, send("PUT", notePath, Map.of("note", "覆盖", "previousNote", "abc"), true));
    status(409, send("PUT", notePath, Map.of("note", "覆盖", "previousNote", ""), true));
    status(200, send("PUT", notePath, Map.of("note", "", "previousNote", "ABC"), true));
    status(404, send("PUT", path + "/movies/3", Map.of("note", "未加入"), true));
    status(200, send("PUT", path + "/movies/2", Map.of("note", " 重看这一个场景 "), true));
    status(200, send("POST", path + "/movies/2/move", Map.of("direction", "up"), true));
    var exported = read(send("GET", path + "/export", null, false));
    assertEquals("cinematch.collection.v1", exported.path("format").asText());
    assertEquals(2, exported.path("items").get(0).path("movie").path("id").asLong());
    assertEquals("重看这一个场景", exported.path("items").get(0).path("note").asText());
    login(newAccount("USER"));
    assertEquals(0, read(send("GET", "/me/collections", null, false)).size());
    status(404, send("GET", path, null, false));
    status(404, send("PUT", path + "/cover", Map.of("movieId", 1), true));
    status(404, send("PUT", path + "/details", info, true));
    status(404, send("PUT", notePath, Map.of("note", "他人", "previousNote", ""), true));
    status(404, send("GET", path + "/export", null, false));
    status(404, send("POST", path + "/movies", Map.of("movieIds", List.of(3)), true));
    status(404, send("DELETE", path, null, true));
    login(owner);
    status(200, send("PUT", "/me/reviews/2", Map.of("stars", 5, "body", "独立保存的评分"), true));
    status(200, send("DELETE", path + "/movies/2", null, true));
    assertTrue(
        read(send("GET", path, null, false)).path("collection").path("coverMovieId").isNull());
    status(200, send("DELETE", path, null, true));
    assertEquals(5, read(send("GET", "/me/reviews/2", null, false)).path("stars").asInt());
    status(404, send("GET", path, null, false));
  }

  @Test
  void libraryReadsHandleEmptyResultsTiesAndFilteredPageOverflow() throws Exception {
    String name = newAccount("USER");
    login(name);
    long user = accounts.findId(name);
    var empty = read(send("GET", "/me/library/summary", null, false));
    assertTrue(empty.path("average").isNull());
    assertEquals(0, empty.path("rated").asLong());
    assertEquals(0, empty.path("genres").size());
    jdbc.update("""
        INSERT INTO library_entries(user_id,movie_id,status,updated_at)
        SELECT ?,id,'WATCHED','2025-01-01 00:00:00' FROM movies WHERE id IN (1,2,3)
        """, user);
    jdbc.update("""
        INSERT INTO reviews(user_id,movie_id,stars,updated_at)
        SELECT ?,id,4,'2025-01-01 00:00:00' FROM movies WHERE id IN (2,3,4)
        """, user);
    var state = read(send("GET", "/me/library/state", null, false));
    assertEquals(3, state.path("entries").get(0).path("movieId").asLong());
    assertEquals(4, state.path("reviews").get(0).path("movieId").asLong());
    var rated = read(send("GET", "/me/library/page?tab=RATED&sort=rating&page=3&size=1", null, false));
    assertEquals(3, rated.path("total").asLong());
    assertEquals(4, rated.path("items").get(0).path("movie").path("id").asLong());
    assertTrue(rated.path("items").get(0).path("status").isNull());
    var filtered = "/me/library/page?tab=WATCHED&sort=title&q=Interstellar&size=1";
    var first = read(send("GET", filtered, null, false));
    assertEquals(1, first.path("total").asLong());
    assertTrue(first.path("items").get(0).path("stars").isNull());
    var beyond = read(send("GET", filtered + "&page=2", null, false));
    assertEquals(1, beyond.path("total").asLong());
    assertEquals(0, beyond.path("items").size());
    var recent = read(send("GET", "/me/library/page?size=1&page=2", null, false));
    assertEquals(3, recent.path("total").asLong());
    assertEquals(2, recent.path("items").get(0).path("movie").path("id").asLong());
    for (var tab : List.of("RATED", "ALL", "WATCHED", "WATCHLIST")) {
      var overflow = read(send("GET", "/me/library/page?sort=rating&page=10000&tab=" + tab, null, false));
      assertEquals(tab.equals("WATCHLIST") ? 0 : 3, overflow.path("total").asLong());
      assertEquals(0, overflow.path("items").size());
    }
    var none = read(send("GET", "/me/library/page?q=NonexistentFilm&page=2", null, false));
    assertEquals(0, none.path("total").asLong());
    assertEquals(0, none.path("items").size());
    var summary = read(send("GET", "/me/library/summary", null, false));
    assertEquals(3, summary.path("watched").asLong());
    assertEquals(3, summary.path("rated").asLong());
    assertEquals(jdbc.queryForObject("SELECT SUM(runtime) FROM movies WHERE id IN (1,2,3)",
        Long.class).longValue(), summary.path("minutes").asLong());
  }

  @Test
  void libraryPagesAndSummaryPreserveRemovedRatingsAndUndoIsAtomic() throws Exception {
    login(newAccount("USER"));
    status(
        200,
        send(
            "PUT",
            "/me/library/batch",
            Map.of("movieIds", List.of(1, 2, 3, 4), "action", "WATCHLIST"),
            true));
    status(200, send("PUT", "/me/reviews/1", Map.of("stars", 5, "body", "分页仍保留短评"), true));
    status(200, send("PUT", "/me/reviews/2", Map.of("stars", 3, "body", ""), true));
    status(200, send("DELETE", "/me/library/1", null, true));
    var state = read(send("GET", "/me/library/state", null, false));
    assertEquals(0, state.path("movies").size());
    assertEquals(3, state.path("entries").size());
    for (var review : state.path("reviews")) assertEquals("", review.path("body").asText());
    var all = read(send("GET", "/me/library/page?size=1", null, false));
    assertEquals(3, all.path("total").asLong());
    assertEquals(1, all.path("items").size());
    var rated = read(send("GET", "/me/library/page?tab=RATED&sort=rating&size=1", null, false));
    assertEquals(2, rated.path("total").asLong());
    assertEquals(1, rated.path("items").get(0).path("movie").path("id").asLong());
    assertEquals("分页仍保留短评", rated.path("items").get(0).path("body").asText());
    var summary = read(send("GET", "/me/library/summary", null, false));
    assertEquals(2, summary.path("watching").asLong());
    assertEquals(1, summary.path("watched").asLong());
    assertEquals(4.0, summary.path("average").asDouble());
    var entries = new ArrayList<Map<String, Object>>();
    Map<String, Object> remove = new HashMap<>();
    remove.put("movieId", 2);
    remove.put("status", null);
    entries.add(remove);
    entries.add(Map.of("movieId", 3, "status", "WATCHED"));
    entries.add(Map.of("movieId", 99999999, "status", "WATCHED"));
    status(404, send("PUT", "/me/library/restore", Map.of("entries", entries), true));
    assertEquals(3, read(send("GET", "/me/library/state", null, false)).path("entries").size());
    entries.removeLast();
    status(200, send("PUT", "/me/library/restore", Map.of("entries", entries), true));
    assertEquals(2, read(send("GET", "/me/library/state", null, false)).path("entries").size());
    status(400, send("GET", "/me/library/page?sort=invalid", null, false));
    status(400, send("GET", "/me/library/page?size=49", null, false));
    login(newAccount("USER"));
    assertEquals(
        0, read(send("GET", "/me/library/page?tab=RATED", null, false)).path("total").asLong());
  }

  @Test
  void catalogCombinesGenreYearsAndRuntimeWithStablePaging() throws Exception {
    var query = "/movies?yearFrom=1990&yearTo=2020&maxRuntime=120&size=2&sort=recent";
    var first = read(send("GET", query, null, false));
    assertTrue(first.path("total").asLong() > 2);
    Set<Long> ids = new HashSet<>();
    for (var movie : first.path("items")) {
      ids.add(movie.path("id").asLong());
      assertTrue(movie.path("releaseYear").asInt() >= 1990);
      assertTrue(movie.path("releaseYear").asInt() <= 2020);
      assertTrue(movie.path("runtime").asInt() <= 120);
    }
    for (var movie : read(send("GET", query + "&page=2", null, false)).path("items"))
      assertFalse(ids.contains(movie.path("id").asLong()));
    for (String invalid :
        List.of(
            "yearFrom=1800",
            "yearTo=2101",
            "yearFrom=2020&yearTo=1990",
            "maxRuntime=121",
            "genre=invalid")) status(400, send("GET", "/movies?" + invalid, null, false));
  }

  @Test
  void concurrentTopicsShareTheLastAvailableSlot(@Autowired TopicController topics) throws Exception {
    String title = UUID.randomUUID().toString();
    var input = new TopicController.Input(title, "", "", 0, 0, 0, 0, false);
    try {
      for (int n = topics.all().size(); n < 49; n++) topics.create(input);
      var start = new java.util.concurrent.CyclicBarrier(4);
      try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var tasks = java.util.stream.IntStream.range(0, 4).mapToObj(i -> pool.submit(() -> {
          start.await(5, java.util.concurrent.TimeUnit.SECONDS);
          try {
            topics.create(input);
            return 1;
          } catch (org.springframework.web.server.ResponseStatusException rejected) {
            assertEquals(400, rejected.getStatusCode().value());
            return 0;
          }
        })).toList();
        int accepted = 0;
        for (var task : tasks) accepted += task.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, accepted);
      }
      assertEquals(50, jdbc.queryForObject("SELECT COUNT(*) FROM catalog_topics", Integer.class));
    } finally {
      jdbc.update("DELETE FROM catalog_topics WHERE title=?", title);
    }
  }

  @Test
  void topicsAreValidatedAndOnlyEnabledTopicsArePublic() throws Exception {
    login(newAccount("USER"));
    status(403, send("GET", "/admin/topics", null, false));
    login(newAccount("ADMIN"));
    Map<String, Object> input =
        new HashMap<>(
            Map.of(
                "title",
                "测试专题",
                "description",
                "组合筛选",
                "genre",
                "动画",
                "yearFrom",
                2000,
                "yearTo",
                2025,
                "maxRuntime",
                120,
                "position",
                5,
                "enabled",
                false));
    var response = send("POST", "/admin/topics", input, true);
    status(201, response);
    String id = read(response).path("id").asText();
    assertFalse(send("GET", "/topics", null, false).body().contains(id));
    input.put("enabled", true);
    status(200, send("PUT", "/admin/topics/" + id, input, true));
    assertTrue(send("GET", "/topics", null, false).body().contains(id));
    input.put("yearFrom", 2026);
    status(400, send("PUT", "/admin/topics/" + id, input, true));
    status(200, send("DELETE", "/admin/topics/" + id, null, true));
    assertFalse(send("GET", "/topics", null, false).body().contains(id));
  }

  @Test
  void recommendationObservationRequiresExposureRespectsOwnershipAndOptOut() throws Exception {
    var guest = read(send("GET", "/recommendations", null, false));
    assertTrue(guest.get(0).path("requestId").isNull());
    String owner = newAccount("USER");
    login(owner);
    var picks = read(send("GET", "/recommendations", null, false));
    String requestId = picks.get(0).path("requestId").asText();
    long movie = picks.get(0).path("movie").path("id").asLong();
    Map<String, Object> event =
        Map.of("requestId", requestId, "movieId", movie, "event", "exposure");
    status(403, send("POST", "/me/recommendation-events", event, false));
    login(newAccount("USER"));
    status(404, send("POST", "/me/recommendation-events", event, true));
    login(owner);
    status(200, send("PUT", "/me/library/" + movie, Map.of("status", "WATCHLIST"), true));
    var db = jdbc;
    assertNull(
        db.queryForObject(
            "SELECT saved_at FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            java.sql.Timestamp.class,
            requestId,
            movie));
    status(200, send("POST", "/me/recommendation-events", event, true));
    var exposed =
        db.queryForObject(
            "SELECT exposed_at FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            java.sql.Timestamp.class,
            requestId,
            movie);
    status(200, send("POST", "/me/recommendation-events", event, true));
    assertEquals(
        exposed,
        db.queryForObject(
            "SELECT exposed_at FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            java.sql.Timestamp.class,
            requestId,
            movie));
    status(
        200,
        send(
            "POST",
            "/me/recommendation-events",
            Map.of("requestId", requestId, "movieId", movie, "event", "click"),
            true));
    status(200, send("PUT", "/me/library/" + movie, Map.of("status", "WATCHLIST"), true));
    status(200, send("PUT", "/me/reviews/" + movie, Map.of("stars", 5, "body", "来自真实曝光"), true));
    assertNotNull(
        db.queryForObject(
            "SELECT saved_at FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            java.sql.Timestamp.class,
            requestId,
            movie));
    assertEquals(
        5,
        db.queryForObject(
            "SELECT rating_stars FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            Integer.class,
            requestId,
            movie));
    status(403, send("GET", "/admin/recommendation-metrics", null, false));
    status(200, send("PUT", "/me/recommendation-settings", Map.of("enabled", false), true));
    assertTrue(
        read(send("GET", "/recommendations", null, false)).get(0).path("requestId").isNull());
    status(200, send("DELETE", "/me/recommendation-history", null, true));
    assertEquals(
        0,
        db.queryForObject(
            "SELECT COUNT(*) FROM recommendation_runs WHERE user_id=?",
            Long.class,
            accounts.findByUsername(owner).id()));
    assertEquals(5, read(send("GET", "/me/reviews/" + movie, null, false)).path("stars").asInt());
    login(newAccount("ADMIN"));
    status(200, send("GET", "/admin/recommendation-metrics?days=30", null, false));
    status(400, send("GET", "/admin/recommendation-metrics?days=1", null, false));
  }

  @Test
  void experimentMetricsUseServedMetadataAndSeparateArmsFromHistoricalRuns() throws Exception {
    String version = newAccount("ADMIN");
    login(version);
    long user = accounts.findByUsername(version).id();
    // Synthetic snapshots differ from the current catalog. Only the first two films are exposed.
    var picks = List.of(snapshotPick(1, 20), snapshotPick(2, 100), snapshotPick(3, 50));
    var control = new Experiment("first", "control", 100);
    var treatment = new Experiment("first", "treatment", 100);
    String legacy = observation.record(user, "balanced", 3, picks, version);
    String first = observation.record(user, "balanced", 3, picks, version, control);
    String second = observation.record(user, "balanced", 3, picks, version, control);
    String third = observation.record(user, "balanced", 3, picks, version, treatment);
    observation.record(user, "balanced", 3, picks, version, new Experiment("second", "control", 100));
    observation.event(version, legacy, 1, "exposure");
    observation.event(version, first, 1, "exposure");
    observation.event(version, second, 1, "click");
    observation.event(version, second, 2, "exposure");
    observation.event(version, third, 2, "exposure");
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(long_tail) FROM recommendation_observations WHERE run_id=?", Integer.class, legacy));
    assertEquals(List.of(1L, 3L), jdbc.queryForList(
        "SELECT movie_id FROM recommendation_observations WHERE run_id=? AND long_tail ORDER BY position",
        Long.class, first));

    var response = send("GET", "/admin/recommendation-metrics?days=7", null, false);
    status(200, response);
    Map<String, JsonNode> groups = new HashMap<>();
    for (var group : read(response).path("groups")) {
      if (!version.equals(group.path("version").asText())) continue;
      String key = group.get("experimentId").isNull()
          ? "legacy" : group.get("experimentId").asText() + "/" + group.get("experimentArm").asText();
      assertNull(groups.put(key, group));
    }
    assertEquals(Set.of("legacy", "first/control", "first/treatment", "second/control"), groups.keySet());
    var old = groups.get("legacy");
    assertTrue(old.get("experimentArm").isNull());
    assertTrue(old.get("tailExposed").isNull());
    assertTrue(old.get("tailShare").isNull());
    assertEquals(1, old.get("distinctExposed").asInt());
    var group = groups.get("first/control");
    assertEquals(1, group.get("users").asInt());
    assertEquals(2, group.get("requests").asInt());
    assertEquals(6, group.get("served").asInt());
    assertEquals(3, group.get("exposed").asInt());
    assertEquals(2, group.get("distinctExposed").asInt());
    assertEquals(2, group.get("tailExposed").asInt());
    assertEquals(2.0 / 3, group.get("tailShare").asDouble(), 1e-9);
    assertEquals(0.0, groups.get("first/treatment").get("tailShare").asDouble());
    var unseen = groups.get("second/control");
    assertEquals(0, unseen.get("distinctExposed").asInt());
    assertEquals(0, unseen.get("tailExposed").asInt());
    assertTrue(unseen.get("tailShare").isNull());

    observation.setting(version, false);
    assertNull(observation.record(user, "balanced", 3, picks, version, control));
    observation.clear(version);
    assertTrue(observation.metrics(7).stream().noneMatch(m -> version.equals(m.version())));
  }

  private Pick snapshotPick(long id, int votes) {
    var movie = new Movie(id, "测试电影", "Test", 2000, "剧情", 90, 8, votes, "导演", "中国",
        "", "/p", "/b", false, "demo", null, null, null);
    return new Pick(movie, "", false);
  }

  @Test
  void dismissalCreditsOnlyItsCardAndMetricsKeepIndependentDenominators() throws Exception {
    var admin = newAccount("ADMIN");
    login(admin);
    var run = observationRun(accounts.findByUsername(admin).id(), admin, 1, 2, 3);
    var before = metricGroup(admin);
    assertTrue(before.path("dismissRate").isNull());
    assertTrue(before.path("highRatingShare").isNull());
    var path = "/me/feedback/1?requestId=" + run;
    status(403, send("PUT", path, null, false));
    status(400, send("POST", "/me/recommendation-events",
        Map.of("requestId", run, "movieId", 1, "event", "dismiss"), true));
    status(200, send("PUT", path, null, true));
    var first = jdbc.queryForMap(
        "SELECT exposed_at,dismissed_at,exposure_order FROM recommendation_observations"
            + " WHERE run_id=? AND movie_id=1", run);
    status(200, send("PUT", path, null, true));
    status(200, send("DELETE", "/me/feedback/1", null, true));
    assertEquals(first, jdbc.queryForMap(
        "SELECT exposed_at,dismissed_at,exposure_order FROM recommendation_observations"
            + " WHERE run_id=? AND movie_id=1", run));
    var hidden = metricGroup(admin);
    assertEquals(1, hidden.path("exposed").asInt());
    assertEquals(1, hidden.path("dismissed").asInt());
    assertEquals(1.0, hidden.path("dismissRate").asDouble());
    assertEquals(0, hidden.path("clicked").asInt());
    assertTrue(hidden.path("highRatingShare").isNull());
    for (int id : List.of(2, 3)) {
      status(200, send("POST", "/me/recommendation-events",
          Map.of("requestId", run, "movieId", id, "event", "exposure"), true));
      status(200, send("PUT", "/me/reviews/" + id,
          Map.of("stars", id == 2 ? 2 : 5, "body", ""), true));
    }
    var group = metricGroup(admin);
    assertEquals(3, group.path("exposed").asInt());
    assertEquals(2, group.path("rated").asInt());
    assertEquals(1, group.path("lowRated").asInt());
    assertEquals(1, group.path("highlyRated").asInt());
    assertEquals(.5, group.path("highRatingShare").asDouble());
    assertEquals(1 / 3.0, group.path("dismissRate").asDouble(), 1e-9);
  }

  private String observationRun(long user, String version, long... movies) {
    String run = UUID.randomUUID().toString();
    jdbc.update("INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment)"
        + " VALUES(?,?,?,'balanced','new')", run, user, version);
    for (int i = 0; i < movies.length; i++)
      jdbc.update("INSERT INTO recommendation_observations(run_id,movie_id,position) VALUES(?,?,?)",
          run, movies[i], i + 1);
    return run;
  }

  @Test
  void exposureBatchValidatesAllCardsAndKeepsPerMovieOrder() throws Exception {
    var path = "/me/recommendation-exposures";
    String name = newAccount("USER");
    long user = accounts.findByUsername(name).id();
    String first = observationRun(user, name, 1, 2);
    String run = observationRun(user, name, 1, 2, 3, 4);
    var batch = Map.of("requestId", run, "movieIds", List.of(1, 2, 2, 3));
    status(401, send("POST", path, batch, true));
    login(newAccount("USER"));
    status(404, send("POST", path, batch, true));
    login(name);
    status(403, send("POST", path, batch, false));
    for (var ids : List.of(List.of(), List.of(0), Arrays.asList(1, null), Collections.nCopies(13, 1)))
      status(400, send("POST", path, Map.of("requestId", run, "movieIds", ids), true));
    status(404, send("POST", path, Map.of("requestId", run, "movieIds", List.of(1, 5)), true));
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(exposed_at) FROM recommendation_observations WHERE run_id=?", Integer.class, run));

    observation.event(name, first, 1, "exposure");
    observation.event(name, run, 2, "click");
    status(200, send("POST", path, batch, true));
    String orders = "SELECT exposure_order FROM recommendation_observations WHERE run_id=? ORDER BY movie_id";
    assertEquals(List.of(2L, 1L, 1L, 0L), jdbc.queryForList(orders, Long.class, run));
    observation.expose(name, first, List.of(1L, 2L));
    status(200, send("POST", path, batch, true));
    assertEquals(List.of(2L, 1L, 1L, 0L), jdbc.queryForList(orders, Long.class, run));
    assertEquals(List.of(1L, 2L), jdbc.queryForList(orders, Long.class, first));
    assertEquals(List.of(2L), jdbc.queryForList(
        "SELECT movie_id FROM recommendation_observations WHERE run_id=? AND clicked_at IS NOT NULL",
        Long.class, run));
    observation.setting(name, false);
    status(200, send("POST", path, Map.of("requestId", run, "movieIds", List.of(4)), true));
    assertEquals(List.of(2L, 1L, 1L, 0L), jdbc.queryForList(orders, Long.class, run));
    observation.clear(name);
    observation.setting(name, true);
    status(404, send("POST", path, batch, true));
  }

  @Test
  void exposureLookupIsScopedToTheOwnerAndClearedWithHistory() {
    String ownerName = newAccount("USER");
    long owner = accounts.findByUsername(ownerName).id();
    String otherName = newAccount("USER");
    long other = accounts.findByUsername(otherName).id();
    String foreign = observationRun(other, "foreign", 1, 2, 3);
    observation.expose(otherName, foreign, List.of(1L, 2L, 3L));
    String first = observationRun(owner, "first", 1, 2, 3);
    observation.event(ownerName, first, 1, "click");
    observation.dismiss(owner, first, 2);
    observation.event(ownerName, first, 3, "exposure");
    String second = observationRun(owner, "second", 1, 2, 3);
    observation.expose(ownerName, second, List.of(1L, 2L, 3L));
    String orders = "SELECT exposure_order FROM recommendation_observations"
        + " WHERE exposure_user_id=? ORDER BY exposure_order";
    assertEquals(List.of(1L, 1L, 1L, 2L, 2L, 2L), jdbc.queryForList(orders, Long.class, owner));
    observation.clear(ownerName);
    assertTrue(jdbc.queryForList(orders, Long.class, owner).isEmpty());
    assertEquals(List.of(1L, 1L, 1L), jdbc.queryForList(orders, Long.class, other));
    observation.expose(ownerName, observationRun(owner, "after-clear", 1), List.of(1L));
    assertEquals(List.of(1L), jdbc.queryForList(orders, Long.class, owner));
  }

  @Test
  void retentionUsesSubsecondTimeBeforeComparingIds() {
    long owner = accounts.findByUsername(newAccount("USER")).id();
    var base = java.time.Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    var early = java.sql.Timestamp.from(base.plusMillis(100));
    var late = java.sql.Timestamp.from(base.plusMillis(101));
    // With second-only timestamps the older ID sorts last and a newer request is lost.
    String older = "zz-" + owner;
    jdbc.batchUpdate(
        "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,created_at)"
            + " VALUES(?,?,'test','balanced','new',?)",
        java.util.stream.IntStream.range(0, 200)
            .mapToObj(i -> new Object[] {i == 0 ? older : "aa-" + owner + "-" + i,
                owner, i == 0 ? early : late}).toList());
    observation.record(owner, "balanced", 0, List.of(snapshotPick(1, 100)));
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_runs WHERE id=?", Integer.class, older));
    assertEquals(200, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_runs WHERE user_id=?", Integer.class, owner));
  }

  @Test
  void simultaneousBatchesAndClicksAllocateOneOrderPerCard() throws Exception {
    String name = newAccount("USER");
    long user = accounts.findByUsername(name).id();
    String first = observationRun(user, "first", 1, 2);
    String second = observationRun(user, "second", 1, 2);
    var start = new java.util.concurrent.CountDownLatch(1);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var tasks = new ArrayList<java.util.concurrent.Future<?>>();
      for (String run : List.of(first, second, first, second)) {
        tasks.add(pool.submit(() -> {
          start.await();
          observation.expose(name, run, List.of(1L, 2L));
          return null;
        }));
        tasks.add(pool.submit(() -> {
          start.await();
          observation.event(name, run, 1, "click");
          return null;
        }));
      }
      start.countDown();
      for (var task : tasks) task.get(15, java.util.concurrent.TimeUnit.SECONDS);
    }
    for (long movie : List.of(1L, 2L))
      assertEquals(List.of(1L, 2L), jdbc.queryForList(
          "SELECT exposure_order FROM recommendation_observations WHERE run_id IN (?,?)"
              + " AND movie_id=? AND exposed_at IS NOT NULL ORDER BY exposure_order",
          Long.class, first, second, movie));
    assertEquals(2, jdbc.queryForObject(
        "SELECT COUNT(clicked_at) FROM recommendation_observations WHERE run_id IN (?,?)",
        Integer.class, first, second));
  }

  @Test
  void retentionTrimsOverflowAndExpiresCardsAtomically() {
    String ownerName = newAccount("USER");
    long owner = accounts.findByUsername(ownerName).id();
    long other = accounts.findByUsername(newAccount("USER")).id();
    var expired = observationRun(owner, "expired", 1);
    var untouched = observationRun(other, "other", 1);
    jdbc.update("UPDATE recommendation_runs SET created_at=? WHERE id=?",
        java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(91))), expired);
    var picks = List.of(snapshotPick(1, 100));
    observation.setting(ownerName, false);
    assertNull(observation.record(owner, "balanced", 0, picks));
    String retained = "SELECT COUNT(*) FROM recommendation_observations WHERE run_id=?";
    assertEquals(1, jdbc.queryForObject(retained, Integer.class, expired));
    observation.setting(ownerName, true);
    // The cleanup and run insert must roll back if the card insert fails.
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
        () -> observation.record(owner, "balanced", 0, List.of(picks.getFirst(), picks.getFirst())));
    assertEquals(1, jdbc.queryForObject(retained, Integer.class, expired));
    String earlier = observation.record(owner, "balanced", 0, picks);
    assertEquals(0, jdbc.queryForObject(retained, Integer.class, expired));
    // Anchor the fixture to the timestamp actually stored by the database, not the JVM clock.
    var stored = jdbc.queryForObject("SELECT created_at FROM recommendation_runs WHERE id=?",
        java.sql.Timestamp.class, earlier);
    var time = java.sql.Timestamp.from(stored.toInstant().plusSeconds(60));
    jdbc.batchUpdate(
        "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,created_at)"
            + " VALUES(?,?,'test','balanced','new',?)",
        java.util.stream.IntStream.range(0, 205)
            .mapToObj(i -> new Object[] {"run-" + owner + "-" + (1000 + i), owner, time}).toList());
    var newest = observation.record(owner, "balanced", 0, picks);
    var remaining = jdbc.queryForList(
        "SELECT id FROM recommendation_runs WHERE user_id=? AND id<>? ORDER BY id",
        String.class, owner, newest);
    assertEquals(199, remaining.size());
    assertEquals("run-" + owner + "-1006", remaining.getFirst());
    assertEquals(0, jdbc.queryForObject(retained, Integer.class, earlier));
    assertEquals(1, jdbc.queryForObject(retained, Integer.class, newest));
    assertEquals(1, jdbc.queryForObject(retained, Integer.class, untouched));

    // At exactly 200 with equal timestamps, evict only the lowest existing ID.
    jdbc.update("UPDATE recommendation_runs SET created_at=? WHERE id=?", time, newest);
    String oldest = jdbc.queryForObject(
        "SELECT id FROM recommendation_runs WHERE user_id=? ORDER BY id LIMIT 1", String.class, owner);
    String next = observation.record(owner, "balanced", 0, picks);
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_runs WHERE id=?", Integer.class, oldest));
    assertEquals(200, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_runs WHERE user_id=?", Integer.class, owner));
    assertEquals(1, jdbc.queryForObject(retained, Integer.class, next));
  }

  private JsonNode metricGroup(String version) throws Exception {
    var response = send("GET", "/admin/recommendation-metrics", null, false);
    status(200, response);
    for (var group : read(response).path("groups"))
      if (version.equals(group.path("version").asText())) return group;
    throw new AssertionError("Missing metrics for " + version);
  }

  @Test
  void missingStaleForeignOrPausedAttributionNeverPreventsHiding() throws Exception {
    String owner = newAccount("USER");
    login(owner);
    long user = accounts.findByUsername(owner).id();
    String active = observationRun(user, owner, 1, 2, 3, 4, 5);
    String other = observationRun(accounts.findByUsername(newAccount("USER")).id(), owner, 1);
    String stale = observationRun(user, owner, 2);
    jdbc.update("UPDATE recommendation_runs SET created_at=? WHERE id=?",
        java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(8))), stale);
    for (String target : List.of("1?requestId=" + other, "2?requestId=" + stale,
        "3?requestId=invalid", "4", "6?requestId=" + active))
      status(200, send("PUT", "/me/feedback/" + target, null, true));
    status(200, send("PUT", "/me/recommendation-settings", Map.of("enabled", false), true));
    status(200, send("PUT", "/me/feedback/5?requestId=" + active, null, true));
    assertEquals(6, read(send("GET", "/me/feedback", null, false)).size());
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_observations WHERE run_id IN (?,?,?)"
            + " AND (dismissed_at IS NOT NULL OR exposed_at IS NOT NULL)",
        Integer.class, active, other, stale));
  }

  @Test
  void equalExposureTimesUseFirstViewOrderForEachMovieAndNotRequestIds() throws Exception {
    var owner = newAccount("USER");
    login(owner);
    long user = accounts.findByUsername(owner).id();
    var runs = new ArrayList<>(List.of(observationRun(user, owner, 1, 2, 3),
        observationRun(user, owner, 1, 2, 3)));
    runs.sort(Comparator.reverseOrder());
    for (long movie = 1; movie <= 3; movie++) {
      var order = movie == 2 ? runs.reversed() : runs;
      for (var run : order) observation.event(owner, run, movie, "exposure");
      // A later click on the earlier card must not change its first-view order.
      observation.event(owner, order.getFirst(), movie, "click");
    }
    jdbc.update("UPDATE recommendation_observations SET exposed_at=CURRENT_TIMESTAMP"
        + " WHERE run_id IN (?,?)", runs.getFirst(), runs.getLast());
    status(200, send("PUT", "/me/library/1", Map.of("status", "WATCHLIST"), true));
    status(200, send("PUT", "/me/library/batch",
        Map.of("movieIds", List.of(2, 3), "action", "WATCHLIST"), true));
    status(200, send("PUT", "/me/reviews/3", Map.of("stars", 4, "body", ""), true));
    for (var run : runs) {
      assertEquals(run.equals(runs.getFirst()) ? List.of(2L) : List.of(1L, 3L),
          jdbc.queryForList("SELECT movie_id FROM recommendation_observations"
              + " WHERE run_id=? AND saved_at IS NOT NULL ORDER BY movie_id", Long.class, run));
    }
    assertEquals(runs.getLast(), jdbc.queryForObject(
        "SELECT run_id FROM recommendation_observations WHERE run_id IN (?,?)"
            + " AND rated_at IS NOT NULL", String.class, runs.getFirst(), runs.getLast()));
  }

  @Test
  void retentionAlwaysKeepsTheJustReturnedRequest() throws Exception {
    login(newAccount("USER"));
    long user = read(send("GET", "/session", null, false)).path("user").path("id").asLong();
    // Same timestamp and lexicographically later IDs reproduce the retention boundary.
    for (int i = 0; i < 200; i++)
      jdbc.update(
          "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,created_at)"
              + " VALUES(?,?,?,?,?,?)",
          "zz-retention-" + user + "-" + i,
          user,
          "fixture",
          "balanced",
          "new",
          java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(60)));
    var picks = read(send("GET", "/recommendations", null, false));
    String run = picks.get(0).path("requestId").asText();
    assertEquals(
        200L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM recommendation_runs WHERE user_id=?", Long.class, user));
    status(
        200,
        send(
            "POST",
            "/me/recommendation-events",
            Map.of(
                "requestId",
                run,
                "movieId",
                picks.get(0).path("movie").path("id").asLong(),
                "event",
                "exposure"),
            true));
  }

  @Test
  void scheduledPruneDrainsMultipleBatchesAndKeepsFreshCards() {
    long user = accounts.findId(newAccount("USER"));
    String recent = observationRun(user, "fresh", 1);
    var old = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(91)));
    var ids = java.util.stream.IntStream.range(0, 205)
        .mapToObj(i -> UUID.randomUUID().toString()).toList();
    jdbc.batchUpdate(
        "INSERT INTO recommendation_runs(id,user_id,algorithm_version,mode,segment,created_at)"
            + " VALUES(?,?,'expired','balanced','new',?)",
        ids.stream().map(id -> new Object[] {id, user, old}).toList());
    jdbc.batchUpdate(
        "INSERT INTO recommendation_observations(run_id,movie_id,position) VALUES(?,1,1)",
        ids.stream().map(id -> new Object[] {id}).toList());
    retention.prune();
    retention.prune();
    assertEquals(List.of(recent), jdbc.queryForList(
        "SELECT id FROM recommendation_runs WHERE user_id=?", String.class, user));
    assertEquals(1, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_observations WHERE run_id=?", Integer.class, recent));
    assertEquals(0, jdbc.queryForObject(
        "SELECT COUNT(*) FROM recommendation_observations WHERE run_id IN ("
            + String.join(",", Collections.nCopies(ids.size(), "?")) + ")",
        Integer.class, ids.toArray()));
  }

  @Test
  void observationAttributionExpiresAndRetentionRemovesOldRuns() throws Exception {
    String owner = newAccount("USER");
    login(owner);
    var picks = read(send("GET", "/recommendations", null, false));
    String run = picks.get(0).path("requestId").asText();
    long movie = picks.get(0).path("movie").path("id").asLong();
    var past = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(8)));
    jdbc.update("UPDATE recommendation_observations SET exposed_at=? WHERE run_id=?", past, run);
    status(200, send("PUT", "/me/reviews/" + movie, Map.of("stars", 4, "body", ""), true));
    assertNull(
        jdbc.queryForObject(
            "SELECT rated_at FROM recommendation_observations WHERE run_id=? AND movie_id=?",
            java.sql.Timestamp.class,
            run,
            movie));
    jdbc.update(
        "UPDATE recommendation_runs SET created_at=? WHERE id=?",
        java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(91))),
        run);
    retention.prune();
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM recommendation_runs WHERE id=?", Long.class, run));
  }

  @Test
  void trainedModelLifecycleAuthorizationAndImmediatePersonalization() throws Exception {
    status(401, send("GET", "/admin/recommender/models", null, false));
    String regular = newAccount("USER");
    login(regular);
    status(403, send("GET", "/admin/recommender/models", null, false));
    String admin = newAccount("ADMIN");
    login(admin);
    status(403, send("POST", "/admin/recommender/disable", null, false));
    status(
        400,
        send(
            "POST",
            "/admin/recommender/models",
            Map.of(
                "dataset",
                "../escape",
                "rank",
                2,
                "iterations",
                2,
                "regularization",
                .1,
                "seed",
                42),
            true));
    List<Long> fixtures = new ArrayList<>();
    List<String> versions = new ArrayList<>();
    var movieIds = jdbc.queryForList("SELECT id FROM movies ORDER BY id LIMIT 8", Long.class);
    try {
      for (int i = 0; i < 5; i++) {
        long id = accounts.findByUsername(newAccount("USER")).id();
        fixtures.add(id);
        for (int j = 0; j < movieIds.size(); j++)
          jdbc.update(
              "INSERT INTO reviews(user_id,movie_id,stars,body) VALUES(?,?,?,?)",
              id,
              movieIds.get(j),
              1 + (i + j) % 5,
              "");
      }
      String first = null;
      for (int version = 0; version < 2; version++) {
        var response =
            send(
                "POST",
                "/admin/recommender/models",
                Map.of(
                    "dataset",
                    "local",
                    "rank",
                    2,
                    "iterations",
                    2,
                    "regularization",
                    .1,
                    "seed",
                    42 + version),
                true);
        status(202, response);
        String id = read(response).path("id").asText();
        versions.add(id);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        String state = "";
        do {
          state =
              jdbc.queryForObject(
                  "SELECT status FROM recommendation_models WHERE id=?", String.class, id);
          if (Set.of("READY", "FAILED").contains(state)) break;
          Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertEquals(
            "READY",
            state,
            jdbc.queryForObject(
                "SELECT error_message FROM recommendation_models WHERE id=?", String.class, id));
        status(200, send("POST", "/admin/recommender/models/" + id + "/activate", null, true));
        status(409, send("DELETE", "/admin/recommender/models/" + id, null, true));
        var exported = send("GET", "/admin/recommender/models/" + id + "/export", null, false);
        status(200, exported);
        assertTrue(read(exported).path("artifact").path("factors").size() >= 8);
        assertFalse(read(exported).path("version").path("summary").path("evaluated").asBoolean());
        if (version == 0) first = id;
      }
      // The persisted pointer and artifact can be loaded by a fresh registry after a restart.
      var secondReader =
          new com.cinematch.recommender.ModelRegistry(
              jdbc,
              new com.cinematch.recommender.TrainingData(
                  System.getProperty("java.io.tmpdir") + "/cinematch-model-tests", jdbc),
              new org.springframework.transaction.support.TransactionTemplate(
                  new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                      jdbc.getDataSource())),
              "",
              false);
      assertEquals(versions.get(1), secondReader.active().id());
      status(200, send("POST", "/admin/recommender/models/" + first + "/activate", null, true));
      login(regular);
      assertFalse(
          read(send("GET", "/recommendations/status", null, false)).path("ready").asBoolean());
      var starters = read(send("GET", "/me/recommendations/starters", null, false));
      assertTrue(starters.size() >= 3);
      for (int i = 0; i < 3; i++)
        status(
            200,
            send(
                "PUT",
                "/me/reviews/" + starters.get(i).path("id").asLong(),
                Map.of("stars", i + 3, "body", ""),
                true));
      var ready = read(send("GET", "/recommendations/status", null, false));
      assertTrue(ready.path("ready").asBoolean());
      assertEquals(3, ready.path("mappedRatings").asInt());
      assertFalse(ready.path("tasteGenres").isEmpty());
      var picks = read(send("GET", "/recommendations", null, false));
      assertFalse(picks.isEmpty());
      assertEquals("als-hybrid", picks.get(0).path("engine").asText());
      assertEquals(first, picks.get(0).path("modelVersion").asText());
      var page = read(send("GET", "/recommendations/page", null, false));
      assertEquals(ready, page.path("status"));
      assertEquals(first, page.path("picks").get(0).path("modelVersion").asText());
      assertFalse(page.path("status").has("scores"));
      status(200, send("DELETE", "/me/reviews/" + starters.get(0).path("id").asLong(), null, true));
      assertFalse(
          read(send("GET", "/recommendations/status", null, false)).path("ready").asBoolean());
      login(admin);
      status(200, send("POST", "/admin/recommender/disable", null, true));
      assertTrue(
          read(send("GET", "/recommendations/status", null, false)).path("modelVersion").isNull());
      for (String id : versions)
        status(200, send("DELETE", "/admin/recommender/models/" + id, null, true));
    } finally {
      jdbc.update("UPDATE recommendation_model_state SET active_model_id=NULL WHERE id=1");
      for (String id : versions) jdbc.update("DELETE FROM recommendation_models WHERE id=?", id);
      fixtures.add(accounts.findByUsername(regular).id());
      fixtures.add(accounts.findByUsername(admin).id());
      for (long id : fixtures) jdbc.update("DELETE FROM users WHERE id=?", id);
    }
  }

  @Test
  void externalTrainingChecksIdentityHashesAndSeparateUserNamespaces() throws Exception {
    var root = java.nio.file.Files.createTempDirectory("cinematch-training-");
    var directory = java.nio.file.Files.createDirectories(root.resolve("datasets/fixture"));
    var movies =
        jdbc.query(
            "SELECT * FROM movies ORDER BY id LIMIT 5",
            (r, n) -> com.cinematch.movie.MovieRows.read(r));
    long siteUser = accounts.findByUsername(newAccount("USER")).id();
    try {
      StringBuilder csv = new StringBuilder("userId,movieId,rating,timestamp\n");
      for (int u = 0; u < 5; u++)
        for (int i = 0; i < 5; i++)
          csv.append(siteUser + u).append(',').append(1001 + i).append(",4,1\n");
      List<com.cinematch.recommender.TrainingData.Mapping> mappings = new ArrayList<>();
      for (int i = 0; i < 5; i++) {
        var m = movies.get(i);
        mappings.add(
            new com.cinematch.recommender.TrainingData.Mapping(
                m.id(),
                1001 + i,
                m.title(),
                m.releaseYear(),
                m.sourceUrl(),
                "tt000000" + (i + 1),
                "test-fixture"));
        jdbc.update(
            "INSERT INTO reviews(user_id,movie_id,stars,body) VALUES(?,?,5,'')", siteUser, m.id());
      }
      java.nio.file.Files.writeString(directory.resolve("ratings.csv"), csv);
      java.nio.file.Files.writeString(
          directory.resolve("mappings.json"), json.writeValueAsString(mappings));
      Map<String, String> hashes = new HashMap<>();
      for (String file : List.of("ratings.csv", "mappings.json"))
        hashes.put(
            file,
            HexFormat.of()
                .formatHex(
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(java.nio.file.Files.readAllBytes(directory.resolve(file)))));
      java.nio.file.Files.writeString(
          directory.resolve("manifest.json"),
          json.writeValueAsString(
              Map.of(
                  "format",
                  "cinematch.ratings.v1",
                  "ratings",
                  25,
                  "users",
                  5,
                  "items",
                  5,
                  "sha256",
                  hashes)));
      var data = new com.cinematch.recommender.TrainingData(root.toString(), jdbc);
      var manifest = directory.resolve("manifest.json");
      var legacy = java.nio.file.Files.readString(manifest);
      java.nio.file.Files.writeString(manifest, "{\"catalogIdMode\":\"offline\"," + legacy.substring(1));
      assertFalse(data.datasets().stream().filter(d -> d.name().equals("fixture"))
          .findFirst().orElseThrow().available());
      assertThrows(IllegalArgumentException.class,
          () -> data.load("fixture", UUID.randomUUID().toString()));
      java.nio.file.Files.writeString(manifest, legacy);
      var loaded = data.load("fixture", UUID.randomUUID().toString());
      long siteRows =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM reviews WHERE movie_id IN ("
                  + movies.stream()
                      .map(m -> String.valueOf(m.id()))
                      .collect(java.util.stream.Collectors.joining(","))
                  + ")",
              Long.class);
      assertEquals(25 + siteRows, loaded.ratings().size());
      assertTrue(((Number) loaded.summary().get("users")).intValue() >= 6);
      assertTrue(loaded.ratings().stream().anyMatch(r -> r.user() == siteUser));
      assertEquals(5, loaded.ratings().stream().filter(r -> r.user() == -siteUser).count());
      assertEquals(5, loaded.mappings().size());
      assertEquals(siteRows, ((Number) loaded.summary().get("siteRatings")).longValue());
      assertThrows(
          IllegalArgumentException.class,
          () -> data.load("../fixture", UUID.randomUUID().toString()));
      java.nio.file.Files.writeString(directory.resolve("ratings.csv"), "tampered");
      assertThrows(
          IllegalArgumentException.class, () -> data.load("fixture", UUID.randomUUID().toString()));
      var m = movies.getFirst();
      var incorrect =
          new com.cinematch.recommender.TrainingData.Mapping(
              m.id(), 1001, m.title(), m.releaseYear() + 1, m.sourceUrl(), "tt0000001", "test");
      assertFalse(incorrect.matches(m));
    } finally {
      jdbc.update("DELETE FROM users WHERE id=?", siteUser);
      try (var files = java.nio.file.Files.walk(root)) {
        for (var file : files.sorted(Comparator.reverseOrder()).toList())
          java.nio.file.Files.delete(file);
      }
    }
  }
}
