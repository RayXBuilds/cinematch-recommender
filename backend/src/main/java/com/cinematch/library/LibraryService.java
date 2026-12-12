package com.cinematch.library;

import com.cinematch.movie.Movie;
import com.cinematch.movie.RecommendationObservation;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
public class LibraryService {
  private final LibraryMapper library;
  private final LibraryBatchMapper batches;
  private final RecommendationObservation observations;

  public LibraryService(
      LibraryMapper library, LibraryBatchMapper batches, RecommendationObservation observations) {
    this.library = library;
    this.batches = batches;
    this.observations = observations;
  }

  public record Snapshot(
      List<LibraryMapper.Entry> entries, List<Movie> movies, List<LibraryMapper.Review> reviews) {}

  @Transactional(readOnly = true)
  public Snapshot snapshot(long user) {
    return new Snapshot(
        library.entries(user), library.preferenceMovies(user), library.reviews(user));
  }

  // Unlisted movies retain their IDs and remain editable from personal history.
  private void requireMovies(Collection<Long> ids) {
    if (ids.isEmpty() || batches.countMovies(ids) != ids.size())
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这部电影暂时不在片库中");
  }

  public void save(long user, long movie, String status) {
    requireMovies(List.of(movie));
    library.save(user, movie, status);
    observations.attribute(user, movie, "saved", null);
  }

  public void remove(long user, long movie) {
    library.remove(user, movie);
  }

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

  public void review(long user, long movie, int stars, String body) {
    requireMovies(List.of(movie));
    library.review(user, movie, stars, body.strip());
    library.save(user, movie, "WATCHED");
    observations.attribute(user, movie, "rated", stars);
  }

  public void deleteReview(long user, long movie) {
    library.removeReview(user, movie);
  }

  @Transactional(readOnly = true)
  public List<LibraryMapper.PublicReview> publicReviews(long movie) {
    requireMovies(List.of(movie));
    return library.publicReviews(movie);
  }
}
