package com.cinematch.admin;

import com.cinematch.catalog.CatalogRevision;
import com.cinematch.catalog.MovieInput;
import com.cinematch.movie.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin")
public class AdminController {
  private final MovieMapper movies;
  private final MovieSearch search;
  private final JdbcTemplate jdbc;
  private final CatalogRevision revision;

  public AdminController(
      MovieMapper movies,
      MovieSearch search,
      JdbcTemplate jdbc,
      CatalogRevision revision) {
    this.movies = movies;
    this.search = search;
    this.jdbc = jdbc;
    this.revision = revision;
  }

  @GetMapping("/stats")
  public Map<String, Long> stats() {
    return Map.of(
        "movies",
        count("movies"),
        "users",
        count("users"),
        "reviews",
        count("reviews"),
        "saved",
        count("library_entries"));
  }

  private long count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
  }

  @GetMapping("/users")
  public List<Map<String, Object>> users() {
    return jdbc.queryForList(
        "SELECT id,username,display_name,role,created_at FROM users ORDER BY id DESC LIMIT 100");
  }

  @PostMapping("/movies")
  @ResponseStatus(HttpStatus.CREATED)
  @Transactional
  public Map<String, String> create(@Valid @RequestBody MovieInput input) {
    movies.insert(input.movie(0));
    revision.recordChange();
    return Map.of("message", "电影已添加");
  }

  @PutMapping("/movies/{id}")
  @Transactional
  public Map<String, String> update(@PathVariable long id, @Valid @RequestBody MovieInput input) {
    if (movies.update(input.movie(id)) == 0)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "电影不存在");
    revision.recordChange();
    return Map.of("message", "电影已更新");
  }

  @GetMapping("/movies/unlisted")
  public MovieSearch.Page unlisted(
      @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "1") int page) {
    if (q.length() > 100 || page < 1 || page > 10000)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "筛选条件不正确");
    return search.unlisted(q, page);
  }

  public record Visibility(@NotNull Boolean listed) {}

  @PutMapping("/movies/{id}/visibility")
  @Transactional
  public Map<String, String> visibility(@PathVariable long id, @Valid @RequestBody Visibility input) {
    if (movies.setListed(id, input.listed()) == 0 && movies.find(id) == null)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "电影不存在");
    revision.recordChange();
    return Map.of("message", input.listed() ? "已恢复展示" : "已从发现和推荐中隐藏");
  }

  @DeleteMapping("/movies/{id}")
  @Transactional
  public Map<String, String> delete(@PathVariable long id) {
    // Imported titles must not reappear on the next catalog-enabled startup.
    jdbc.update(
        "INSERT INTO catalog_exclusions(source_url)"
            + " SELECT source_url FROM movies WHERE id=? AND source_url IS NOT NULL",
        id);
    if (movies.delete(id) == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "电影不存在");
    revision.recordChange();
    return Map.of("message", "电影已删除");
  }
}
