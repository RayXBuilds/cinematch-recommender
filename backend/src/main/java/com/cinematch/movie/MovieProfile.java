package com.cinematch.movie;

/** Fields used by content ranking, taste summaries and model identity checks. */
public interface MovieProfile {
  long id();
  String title();
  int releaseYear();
  String genres();
  String director();
  String country();
  String sourceUrl();

  record Saved(
      long id, String title, int releaseYear, String genres, String director, String country,
      String sourceUrl) implements MovieProfile {}
}
