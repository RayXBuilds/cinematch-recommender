package com.cinematch.movie;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The public catalog's sparse vectors in candidate order. Personal weights are request-local. */
final class CandidateVectors {
  private final Map<String, Integer> columns;
  private final int[] offsets;
  private final int[] indices;
  private final Rows shared;
  private final int[] normOrder;
  private final double[] rawByColumn;

  CandidateVectors(List<Movie> movies, RecommendationFeatures.Space space) {
    offsets = new int[movies.size() + 1];
    for (int i = 0; i < movies.size(); i++) {
      offsets[i + 1] = offsets[i] + space.vector(movies.get(i).id()).size();
    }
    indices = new int[offsets[movies.size()]];
    var weights = new double[indices.length];
    normOrder = new int[indices.length];
    var raw = new double[indices.length];
    var keys = new HashMap<String, Integer>();
    int position = 0, normPosition = 0;
    for (var movie : movies) {
      // Keep the exact term order used by the map-based scorer, including zero matches.
      for (var entry : space.vector(movie.id()).entrySet()) {
        indices[position] = keys.computeIfAbsent(entry.getKey(), ignored -> keys.size());
        weights[position++] = entry.getValue();
      }
      // Normalization traverses the original HashMap, scoring traverses Map.copyOf.
      // Preserve both orders so personal genre weights give the same rounded scores.
      for (var entry : space.terms().get(movie.id()).raw(space.genreWeights()).entrySet()) {
        int column = keys.get(entry.getKey());
        normOrder[normPosition++] = column;
        raw[column] = entry.getValue();
      }
    }
    shared = new Rows(weights);
    columns = Map.copyOf(keys);
    rawByColumn = Arrays.copyOf(raw, keys.size());
  }

  private double[] project(Map<String, Double> profile) {
    if (profile.isEmpty()) return null;
    var values = new double[columns.size()];
    profile.forEach((term, weight) -> {
      var column = columns.get(term);
      if (column != null) values[column] = weight;
    });
    return values;
  }

  Rows shared() {
    return shared;
  }

  Rows reweighted(Map<String, Double> genreWeights) {
    var raw = rawByColumn.clone();
    genreWeights.forEach((genre, weight) -> {
      var column = columns.get("g:" + genre);
      if (column != null) raw[column] = weight;
    });
    var personal = new double[indices.length];
    for (int row = 0; row < offsets.length - 1; row++) {
      double sum = 0, correction = 0;
      for (int i = offsets[row]; i < offsets[row + 1]; i++) {
        double value = raw[normOrder[i]];
        double adjusted = value * value - correction;
        double next = sum + adjusted;
        correction = (next - sum) - adjusted;
        sum = next;
      }
      double norm = Math.sqrt(sum - correction);
      for (int i = offsets[row]; i < offsets[row + 1]; i++) {
        personal[i] = raw[indices[i]] / norm;
      }
    }
    return new Rows(personal);
  }

  final class Rows {
    private final double[] weights;

    private Rows(double[] weights) {
      this.weights = weights;
    }

    int size() {
      return offsets.length - 1;
    }

    double[] content(Map<String, Double> positive, Map<String, Double> negative) {
      var likes = project(positive);
      var dislikes = project(negative);
      var result = new double[size()];
      for (int i = 0; i < result.length; i++) {
        result[i] = dot(i, likes, -1) - .8 * dot(i, dislikes, -1);
      }
      return result;
    }

    double similarity(int movie, int selected) {
      return dot(movie, null, selected);
    }

    // Profiles are dense. Selected movies have only a few terms, so look them up in place
    // instead of allocating a full catalog-width array for each of the 11 prior picks.
    private double dot(int movie, double[] profile, int selected) {
      if (profile == null && selected < 0) return 0;
      double sum = 0, correction = 0;
      for (int i = offsets[movie]; i < offsets[movie + 1]; i++) {
        double other = profile == null ? weightAt(selected, indices[i]) : profile[indices[i]];
        double adjusted = weights[i] * other - correction;
        double next = sum + adjusted;
        correction = (next - sum) - adjusted;
        sum = next;
      }
      return sum - correction;
    }

    private double weightAt(int row, int column) {
      for (int i = offsets[row]; i < offsets[row + 1]; i++) {
        if (indices[i] == column) return weights[i];
      }
      return 0;
    }
  }
}
