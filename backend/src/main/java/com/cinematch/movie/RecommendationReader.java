package com.cinematch.movie;

import com.cinematch.auth.CurrentAccount;
import com.cinematch.auth.ProfileMapper;
import com.cinematch.config.SnapshotReads;
import com.cinematch.library.LibraryMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Request-local inputs. Release the read transaction before model inference and observation writes. */
@Service
public class RecommendationReader {
  private final SnapshotReads snapshots;
  private final ProfileMapper profiles;
  private final NeighborService neighbors;
  private final RecommendationHistory history;

  public RecommendationReader(
      SnapshotReads snapshots,
      ProfileMapper profiles,
      NeighborService neighbors,
      RecommendationHistory history) {
    this.snapshots = snapshots;
    this.profiles = profiles;
    this.neighbors = neighbors;
    this.history = history;
  }

  public record Inputs(
      long userId,
      NeighborService.Evidence evidence,
      List<LibraryMapper.Entry> entries,
      List<MovieProfile.Saved> history,
      ProfileMapper.Preferences preferences,
      Set<Long> hidden) {}

  public Inputs forRanking(String username) {
    var account = profiles.rankingAccount(username);
    if (account == null) throw CurrentAccount.missing();
    if (!account.hasActivity()) {
      return new Inputs(
          account.id(), new NeighborService.Evidence(List.of(), Map.of()), List.of(), List.of(),
          new ProfileMapper.Preferences(account.preferredGenres(), account.tracking()), Set.of());
    }
    // Never mix preflight preferences with a later snapshot of a viewer's history.
    return snapshots.read(() -> load(account.id()));
  }

  private Inputs load(long user) {
    var state = history.read(user);
    var evidence = neighbors.load(user, state.reviews());
    List<MovieProfile.Saved> movies = state.reviews().isEmpty() && state.entries().isEmpty()
        ? List.of() : history.movies(user);
    return new Inputs(
        user, evidence, state.entries(), movies, state.preferences(), state.hidden());
  }

  public record History(List<MovieProfile.Saved> movies, List<LibraryMapper.Review> reviews) {}

  public History forStatus(String username) {
    return history.status(username);
  }

  public Set<Long> starterExclusions(String username) {
    return history.starterExclusions(username);
  }
}
