package com.cinematch.library;

import com.cinematch.auth.CurrentAccount;
import com.cinematch.config.SnapshotReads;
import com.cinematch.movie.Movie;
import com.cinematch.movie.RecommendationObservation;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class LibraryService {
  private final SnapshotReads snapshots;
  private final LibraryMapper library;
  private final LibraryBatchMapper batches;
  private final RecommendationObservation observations;
  private final JdbcTemplate jdbc;

  public LibraryService(
      SnapshotReads snapshots,
      LibraryMapper library,
      LibraryBatchMapper batches,
      RecommendationObservation observations,
      JdbcTemplate jdbc) {
    this.snapshots = snapshots;
    this.library = library;
    this.batches = batches;
    this.observations = observations;
    this.jdbc = jdbc;
  }

  public record Snapshot(
      List<LibraryMapper.Entry> entries, List<Movie> movies, List<LibraryMapper.Review> reviews) {}

  public Snapshot snapshot(long user) {
    return snapshots.read(
        () -> new Snapshot(library.entries(user), library.preferenceMovies(user), library.reviews(user)));
  }

  // Unlisted movies retain their IDs and remain editable from personal history.
  private void requireMovies(Collection<Long> ids) {
    if (ids.isEmpty() || batches.countMovies(ids) != ids.size())
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这部电影暂时不在片库中");
  }

  @Transactional
  public void save(long user, long movie, String status) {
    requireMovies(List.of(movie));
    library.save(user, movie, status);
    observations.attribute(user, movie, "saved", null);
  }

  @Transactional
  public void remove(long user, long movie) {
    library.remove(user, movie);
  }

  @Transactional
  public int batch(long user, List<Long> movieIds, String action) {
    var ids = new TreeSet<>(movieIds);
    requireMovies(ids);
    if ("REMOVE".equals(action)) {
      batches.remove(user, ids);
    } else {
      batches.save(user, ids, action);
      observations.attributeSaved(user, ids);
    }
    return ids.size();
  }

  @Transactional
  public void restore(String username, List<LibraryMapper.Entry> entries, String expected) {
    long user = CurrentAccount.lockId(jdbc, username);
    if (expected != null) {
      var ids = new TreeSet<Long>();
      for (var entry : entries) ids.add(entry.movieId());
      var current = batches.lockEntries(user, ids);
      boolean matches = "REMOVE".equals(expected)
          ? current.isEmpty()
          : current.size() == ids.size() && current.stream().allMatch(e -> expected.equals(e.status()));
      if (!matches)
        throw new ResponseStatusException(HttpStatus.CONFLICT, "片单状态已改变，无法撤销本次操作");
    }
    restore(user, entries);
  }

  @Transactional
  public void restore(long user, List<LibraryMapper.Entry> entries) {
    // Last occurrence wins, including null (remove). Undo never counts as a new save.
    var states = new TreeMap<Long, String>();
    for (var entry : entries) states.put(entry.movieId(), entry.status());
    requireMovies(states.keySet());
    var groups = new LinkedHashMap<String, List<Long>>();
    states.forEach((id, status) -> groups.computeIfAbsent(status, k -> new ArrayList<>()).add(id));
    groups.forEach(
        (status, ids) -> {
          if (status == null) batches.remove(user, ids);
          else batches.save(user, ids, status);
        });
  }

  @Transactional
  public void review(long user, long movie, int stars, String body) {
    requireMovies(List.of(movie));
    library.review(user, movie, stars, body.strip());
    library.save(user, movie, "WATCHED");
    observations.attribute(user, movie, "rated", stars);
  }

  private long lockEditor(String username, long movie, String version) {
    // A missing review has no row to lock. Serialize first writes on the account too.
    long user = CurrentAccount.lockId(jdbc, username);
    if (version != null) {
      var current = library.lockReview(user, movie);
      if (current == null) current = new LibraryMapper.Review(movie, 0, "");
      if (!current.version().equals(version))
        throw new ResponseStatusException(HttpStatus.CONFLICT, "评分或短评已改变，请核对最新记录");
    }
    return user;
  }

  @Transactional
  public String review(String username, long movie, int stars, String body, String version) {
    long user = lockEditor(username, movie, version);
    review(user, movie, stars, body);
    return new LibraryMapper.Review(movie, stars, body.strip()).version();
  }

  @Transactional
  public void deleteReview(String username, long movie, String version) {
    long user = lockEditor(username, movie, version);
    library.removeReview(user, movie);
  }
}
