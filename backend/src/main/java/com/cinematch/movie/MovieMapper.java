package com.cinematch.movie;

import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface MovieMapper {
  String COLUMNS =
      "id,title,original_title,release_year,genres,runtime,rating,rating_count,director,country,synopsis,poster_url,backdrop_url,featured,data_source,source_id,source_url,source_snapshot";

  @Update("UPDATE movies SET listed=#{listed} WHERE id=#{id}")
  int setListed(@Param("id") long id, @Param("listed") boolean listed);

  @Select("SELECT " + COLUMNS + " FROM movies WHERE id = #{id}")
  Movie find(long id);

  int CANDIDATE_LIMIT = 5000;
  String CANDIDATE_ORDER = " ORDER BY featured DESC, rating_count DESC, id ASC LIMIT ";

  // One lookahead row distinguishes an exact fit from a truncated pool without a count query.
  @Select("SELECT " + COLUMNS + " FROM movies WHERE listed=TRUE" + CANDIDATE_ORDER + (CANDIDATE_LIMIT + 1))
  List<Movie> candidates();

  @Select(
      "<script>SELECT " + COLUMNS + " FROM movies WHERE listed=TRUE"
          + "<if test='maxRuntime > 0'> AND runtime > 0 AND runtime &lt;= #{maxRuntime}</if>"
          + "<if test='genres != null'> AND REGEXP_LIKE(genres, #{genres})</if>"
          + CANDIDATE_ORDER + CANDIDATE_LIMIT + "</script>")
  List<Movie> filteredCandidates(@Param("genres") String genres, @Param("maxRuntime") int maxRuntime);

  @Select("SELECT " + COLUMNS + " FROM movies WHERE listed=TRUE AND featured=TRUE ORDER BY id LIMIT 3")
  List<Movie> featured();

  @Insert(
      "INSERT INTO"
          + " movies(title,original_title,release_year,genres,runtime,rating,rating_count,director,country,synopsis,poster_url,backdrop_url,featured)"
          + " VALUES(#{title},#{originalTitle},#{releaseYear},#{genres},#{runtime},#{rating},#{ratingCount},#{director},#{country},#{synopsis},#{posterUrl},#{backdropUrl},#{featured})")
  void insert(Movie movie);

  @Update(
      "UPDATE movies SET"
          + " title=#{title},original_title=#{originalTitle},release_year=#{releaseYear},genres=#{genres},runtime=#{runtime},rating=#{rating},rating_count=#{ratingCount},director=#{director},country=#{country},synopsis=#{synopsis},poster_url=#{posterUrl},backdrop_url=#{backdropUrl},featured=#{featured},"
          + " data_source='manual' WHERE id=#{id}")
  int update(Movie movie);

  @Delete("DELETE FROM movies WHERE id=#{id}")
  int delete(long id);
}
