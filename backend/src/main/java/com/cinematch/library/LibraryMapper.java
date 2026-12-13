package com.cinematch.library;

import com.cinematch.movie.Movie;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface LibraryMapper {
  record Entry(long movieId, String status) {}

  record Review(long movieId, int stars, String body) {
    // Compare the content the editor actually saw, even within one timestamp tick.
    String version() {
      try {
        byte[] bytes = (movieId + ":" + stars + ":" + body).getBytes(StandardCharsets.UTF_8);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      } catch (NoSuchAlgorithmException impossible) {
        throw new IllegalStateException(impossible);
      }
    }
  }

  @Select("SELECT movie_id,stars,body FROM reviews WHERE user_id=#{user} AND movie_id=#{movie} FOR UPDATE")
  Review lockReview(@Param("user") long user, @Param("movie") long movie);

  @Select(
      "SELECT movie_id, status FROM library_entries WHERE user_id=#{userId} ORDER BY updated_at"
          + " DESC, movie_id DESC")
  List<Entry> entries(long userId);

  @Select(
      "SELECT movie_id, stars, body FROM reviews WHERE user_id=#{userId} ORDER BY updated_at DESC")
  List<Review> reviews(long userId);

  // Keep the legacy state payload shape without fetching review text for cards or ranking.
  @Select(
      "SELECT movie_id, stars, '' AS body FROM reviews WHERE user_id=#{userId}"
          + " ORDER BY updated_at DESC, movie_id DESC")
  List<Review> ratingSummaries(long userId);

  @Select(
      "SELECT "
          + MovieMapperColumns.PREFIXED
          + " FROM movies m JOIN library_entries l ON m.id=l.movie_id WHERE l.user_id=#{userId}"
          + " ORDER BY l.updated_at DESC, m.id DESC")
  List<Movie> movies(long userId);

  // Start with both (user_id, movie_id) keys. LEFT JOIN keeps H2 from scanning movies first.
  // Both foreign keys guarantee a match, including unlisted films and reviews kept after removal.
  @Select(
      "SELECT "
          + MovieMapperColumns.PREFIXED
          + " FROM (SELECT movie_id FROM library_entries WHERE user_id=#{userId}"
          + " UNION SELECT movie_id FROM reviews WHERE user_id=#{userId}) saved"
          + " LEFT JOIN movies m ON m.id=saved.movie_id ORDER BY m.id")
  // Resolve the record constructor once instead of matching all 18 names for every movie.
  @ConstructorArgs({
    @Arg(column = "id", javaType = long.class),
    @Arg(column = "title", javaType = String.class),
    @Arg(column = "original_title", javaType = String.class),
    @Arg(column = "release_year", javaType = int.class),
    @Arg(column = "genres", javaType = String.class),
    @Arg(column = "runtime", javaType = int.class),
    @Arg(column = "rating", javaType = double.class),
    @Arg(column = "rating_count", javaType = int.class),
    @Arg(column = "director", javaType = String.class),
    @Arg(column = "country", javaType = String.class),
    @Arg(column = "synopsis", javaType = String.class),
    @Arg(column = "poster_url", javaType = String.class),
    @Arg(column = "backdrop_url", javaType = String.class),
    @Arg(column = "featured", javaType = boolean.class),
    @Arg(column = "data_source", javaType = String.class),
    @Arg(column = "source_id", javaType = String.class),
    @Arg(column = "source_url", javaType = String.class),
    @Arg(column = "source_snapshot", javaType = String.class)
  })
  List<Movie> preferenceMovies(long userId);

  @Insert(
      "INSERT INTO library_entries(user_id,movie_id,status) VALUES(#{userId},#{movieId},#{status})"
          + " ON DUPLICATE KEY UPDATE status=#{status}, updated_at=CURRENT_TIMESTAMP")
  void save(
      @Param("userId") long userId, @Param("movieId") long movieId, @Param("status") String status);

  @Delete("DELETE FROM library_entries WHERE user_id=#{userId} AND movie_id=#{movieId}")
  void remove(@Param("userId") long userId, @Param("movieId") long movieId);

  @Insert(
      "INSERT INTO reviews(user_id,movie_id,stars,body)"
          + " VALUES(#{userId},#{movieId},#{stars},#{body}) ON DUPLICATE KEY UPDATE stars=#{stars},"
          + " body=#{body}, updated_at=CURRENT_TIMESTAMP")
  void review(
      @Param("userId") long userId,
      @Param("movieId") long movieId,
      @Param("stars") int stars,
      @Param("body") String body);

  @Delete("DELETE FROM reviews WHERE user_id=#{userId} AND movie_id=#{movieId}")
  void removeReview(@Param("userId") long userId, @Param("movieId") long movieId);

  record Signal(long userId, long movieId, int stars) {}

  class MovieMapperColumns {
    static final String PREFIXED =
        "m.id,m.title,m.original_title,m.release_year,m.genres,m.runtime,m.rating,m.rating_count,m.director,m.country,m.synopsis,m.poster_url,m.backdrop_url,m.featured,m.data_source,m.source_id,m.source_url,m.source_snapshot";
  }
}
