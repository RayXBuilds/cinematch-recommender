package com.cinematch.movie;

import com.cinematch.library.LibraryMapper;
import com.cinematch.library.LibraryMapper.Review;
import com.cinematch.library.LibraryMapper.Signal;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Fetch only the ratings needed for neighbor selection and mean-centered predictions. */
@Service
public class NeighborService {
  private static final int MIN_SHARED = 3;
  private static final int MAX_NEIGHBORS = 40;
  private final LibraryMapper library;
  private final NeighborMapper mapper;

  public NeighborService(LibraryMapper library, NeighborMapper mapper) {
    this.library = library;
    this.mapper = mapper;
  }

  public record Evidence(List<Review> reviews, Map<Long, Double> scores) {}

  // Read the profile, overlaps and selected histories from the same snapshot. This transaction
  // ends before ALS, content ranking or observation writes.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Evidence load(long user) {
    return load(user, library.ratingSummaries(user));
  }

  // The ranking reader already fetched these ratings inside the same snapshot.
  Evidence load(long user, List<Review> reviews) {
    if (reviews.size() < MIN_SHARED
        || reviews.stream().allMatch(r -> r.stars() == reviews.getFirst().stars()))
      return new Evidence(reviews, Map.of());
    List<NeighborMapper.Profile> profiles = mapper.profiles(user);
    var viable =
        profiles.stream().filter(p -> p.sharedCount() >= MIN_SHARED && p.total() >= MIN_SHARED).toList();
    if (viable.size() < 2) return new Evidence(reviews, Map.of());

    // Keep all profile keys in the original order for stable ties, including ineligible peers.
    Map<Long, Peer> peers = new HashMap<>();
    for (var profile : profiles)
      peers.computeIfAbsent(profile.userId(), Peer::new).firstMovie = profile.firstMovie();
    var ids = viable.stream().map(NeighborMapper.Profile::userId).toList();
    var last = profiles.getLast();
    boolean staged = worthStaging(viable);
    add(peers, mapper.ratings(ids, last, staged ? user : null));
    var selected = select(reviews, peers);
    if (selected.size() < 2) return new Evidence(reviews, Map.of());
    if (staged) {
      var winners = selected.stream().map(p -> p.id).toList();
      add(peers, mapper.ratings(winners, last, null));
    }
    return new Evidence(reviews, aggregate(selected));
  }

  // For small or densely overlapping pools a second fetch can cost more than reading all
  // viable peers once. Use a conservative upper bound on both reads combined.
  private static boolean worthStaging(List<NeighborMapper.Profile> viable) {
    if (viable.size() <= MAX_NEIGHBORS) return false;
    int shared = viable.stream().mapToInt(p -> Math.min(p.sharedCount(), p.total())).sum();
    int others =
        viable.stream().mapToInt(NeighborMapper.Profile::total).sorted()
            .limit(viable.size() - MAX_NEIGHBORS).sum();
    return shared < others;
  }

  // Offline evaluation supplies its own train-only signals. Both paths share the same scorer.
  static Map<Long, Double> score(List<Review> reviews, List<Signal> signals) {
    if (reviews.size() < MIN_SHARED || signals.isEmpty()) return Map.of();
    Map<Long, Peer> peers = new HashMap<>();
    add(peers, signals);
    return aggregate(select(reviews, peers));
  }

  private static final class Peer {
    final long id;
    final Map<Long, Integer> ratings = new HashMap<>();
    long firstMovie = Long.MAX_VALUE;
    double similarity;

    Peer(long id) {
      this.id = id;
    }
  }

  private static void add(Map<Long, Peer> peers, List<Signal> signals) {
    for (var row : signals) {
      var peer = peers.computeIfAbsent(row.userId(), Peer::new);
      peer.firstMovie = Math.min(peer.firstMovie, row.movieId());
      peer.ratings.put(row.movieId(), row.stars());
    }
  }

  private static List<Peer> select(List<Review> reviews, Map<Long, Peer> peers) {
    Map<Long, Integer> own = new HashMap<>();
    reviews.forEach(r -> own.put(r.movieId(), r.stars()));
    var selected = new ArrayList<Peer>();
    for (var peer : peers.values()) {
      var common = own.keySet().stream().filter(peer.ratings::containsKey).toList();
      if (common.size() < MIN_SHARED) continue;
      double a = common.stream().mapToDouble(own::get).average().orElse(3);
      double b = common.stream().mapToDouble(peer.ratings::get).average().orElse(3);
      double product = 0, left = 0, right = 0;
      for (long id : common) {
        double x = own.get(id) - a, y = peer.ratings.get(id) - b;
        product += x * y;
        left += x * x;
        right += y * y;
      }
      if (left == 0 || right == 0) continue;
      peer.similarity = product / Math.sqrt(left * right) * common.size() / (common.size() + 8.0);
      if (peer.similarity > .05) selected.add(peer);
    }
    selected.sort(
        Comparator.comparingDouble((Peer peer) -> peer.similarity)
            .reversed()
            .thenComparingLong(peer -> peer.firstMovie));
    return selected.subList(0, Math.min(selected.size(), MAX_NEIGHBORS));
  }

  private static Map<Long, Double> aggregate(List<Peer> selected) {
    if (selected.size() < 2) return Map.of();
    Map<Long, Double> sums = new HashMap<>(), weights = new HashMap<>();
    Map<Long, Integer> counts = new HashMap<>();
    for (var peer : selected) {
      double mean = peer.ratings.values().stream().mapToDouble(Integer::doubleValue).average().orElse(3);
      peer.ratings.forEach(
          (id, stars) -> {
            sums.merge(id, peer.similarity * (stars - mean), Double::sum);
            weights.merge(id, peer.similarity, Double::sum);
            counts.merge(id, 1, Integer::sum);
          });
    }
    Map<Long, Double> result = new HashMap<>();
    sums.forEach(
        (id, sum) -> {
          if (counts.get(id) >= 2)
            result.put(id, Math.max(-1, Math.min(1, sum / (weights.get(id) + 1.5))));
        });
    return result;
  }
}
