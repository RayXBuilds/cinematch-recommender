package com.cinematch.movie;

import com.cinematch.catalog.MovieGenres;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/movies")
public class MovieController {
  private final MovieMapper movies;
  private final CatalogCache catalog;
  private final MovieSearch search;

  public MovieController(MovieMapper movies, CatalogCache catalog, MovieSearch search) {
    this.movies = movies;
    this.catalog = catalog;
    this.search = search;
  }

  @GetMapping
  public MovieSearch.Page search(
      @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String genre,
      @RequestParam(defaultValue = "popular") String sort,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "12") int size,
      @RequestParam(defaultValue = "0") int yearFrom,
      @RequestParam(defaultValue = "0") int yearTo,
      @RequestParam(defaultValue = "0") int maxRuntime) {
    if (page < 1
        || page > 10000
        || size < 1
        || size > 48
        || q.length() > 100
        || (!genre.isEmpty() && !MovieGenres.ALL.contains(genre))
        || !Set.of("popular", "rating", "recent").contains(sort)
        || (yearFrom != 0 && (yearFrom < 1888 || yearFrom > 2100))
        || (yearTo != 0 && (yearTo < 1888 || yearTo > 2100))
        || (yearFrom > 0 && yearTo > 0 && yearFrom > yearTo)
        || !Set.of(0, 90, 120, 180).contains(maxRuntime))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "筛选条件不正确");
    return search.search(new MovieSearch.Query(q, genre, sort, page, size, yearFrom, yearTo, maxRuntime));
  }

  @GetMapping("/featured")
  public List<Movie> featured() {
    return catalog.featured();
  }

  @GetMapping("/{id}")
  public Movie detail(@PathVariable long id) {
    return require(movies, id);
  }

  @GetMapping("/{id}/related")
  public List<Movie> related(@PathVariable long id) {
    var movie = require(movies, id);
    return RelatedMovies.select(movie, catalog.candidates());
  }

  public static Movie require(MovieMapper movies, long id) {
    var movie = movies.find(id);
    if (movie == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这部电影暂时不在片库中");
    return movie;
  }
}
