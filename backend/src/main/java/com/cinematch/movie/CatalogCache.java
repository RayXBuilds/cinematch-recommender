package com.cinematch.movie;

import com.cinematch.catalog.CatalogRevision;
import com.cinematch.catalog.MovieGenres;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Public catalog snapshots only. Personal recommendations are never cached. */
@Component
public class CatalogCache {
  private record Pool(List<Movie> items, boolean truncated) {
    static Pool from(List<Movie> rows) {
      int size = Math.min(rows.size(), MovieMapper.CANDIDATE_LIMIT);
      return new Pool(List.copyOf(rows.subList(0, size)), rows.size() > size);
    }
  }

  // Only public, bounded filters may be shared. Exclusions and preferences remain request-local.
  private record Filter(Set<String> genres, int maxRuntime) {
    Filter {
      genres = Set.copyOf(genres);
      if (!MovieGenres.ALL.containsAll(genres)) throw new IllegalArgumentException("未知的电影类型");
    }

    String genrePattern() {
      if (genres.isEmpty()) return null;
      // Match the same token boundaries as RecommendationFeatures, including legacy separators.
      return "(^|[,/、|])\\s*(" + String.join("|", genres) + ")\\s*([,/、|]|$)";
    }
  }

  private final MovieMapper movies;
  private final CatalogReads<String, Pool> snapshots;
  private final CatalogReads<Filter, List<Movie>> filtered;

  @Autowired
  public CatalogCache(MovieMapper movies) {
    this(movies, System::nanoTime, Duration.ofMinutes(5).toNanos());
  }

  CatalogCache(MovieMapper movies, LongSupplier clock, long ttl) {
    this.movies = movies;
    snapshots = new CatalogReads<>(2, ttl, clock);
    filtered = new CatalogReads<>(2, ttl, clock);
  }

  private Pool snapshot(String key, Supplier<List<Movie>> query) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) return Pool.from(query.get());
    return snapshots.get(key, () -> Pool.from(query.get()));
  }

  public List<Movie> candidates() {
    return snapshot("candidates", movies::candidates).items();
  }

  List<Movie> candidates(Set<String> genres, int maxRuntime) {
    var base = snapshot("candidates", movies::candidates);
    if (!base.truncated() || (genres.isEmpty() && maxRuntime == 0)) return base.items();
    var filter = new Filter(genres, maxRuntime);
    Supplier<List<Movie>> query =
        () -> List.copyOf(movies.filteredCandidates(filter.genrePattern(), maxRuntime));
    if (TransactionSynchronizationManager.isActualTransactionActive()) return query.get();
    return filtered.get(filter, query);
  }

  public List<Movie> featured() {
    return snapshot("featured", movies::featured).items();
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void invalidate(CatalogRevision.Changed event) {
    snapshots.clear();
    filtered.clear();
  }
}
