package com.cinematch.movie;

import com.cinematch.library.LibraryMapper.Signal;
import java.util.*;
import org.apache.ibatis.annotations.*;

@Mapper
public interface NeighborMapper {
  record Profile(long userId, long firstMovie, long lastMovie, int total, int sharedCount) {}

  // Apply both historical caps before filtering. The final peer may have a partial history.
  @Select("""
      SELECT user_id, MIN(movie_id) AS first_movie, MAX(movie_id) AS last_movie,
             COUNT(*) AS total, MAX(shared_count) AS shared_count
      FROM (
        SELECT r.user_id, r.movie_id, n.shared_count
        FROM reviews r JOIN (
          SELECT peer.user_id, COUNT(*) AS shared_count FROM reviews own
          JOIN reviews peer ON own.movie_id=peer.movie_id AND own.user_id != peer.user_id
          WHERE own.user_id=#{userId} GROUP BY peer.user_id HAVING COUNT(*) >= 2
          ORDER BY COUNT(*) DESC, peer.user_id LIMIT 200
        ) n ON r.user_id=n.user_id
        ORDER BY r.user_id, r.movie_id LIMIT 50000
      ) bounded GROUP BY user_id ORDER BY user_id
      """)
  List<Profile> profiles(long userId);

  // Restrict by the last movie of the original prefix even if other peers have been dropped.
  @Select("""
      <script>
      SELECT r.user_id, r.movie_id, r.stars FROM
      <if test='sharedWith != null'>reviews own JOIN</if>
      reviews r
      <if test='sharedWith != null'>ON own.movie_id=r.movie_id</if>
      WHERE r.user_id IN
        <foreach collection='users' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        AND (r.user_id != #{last.userId} OR r.movie_id &lt;= #{last.lastMovie})
        <if test='sharedWith != null'>AND own.user_id=#{sharedWith}</if>
      </script>
      """)
  @ConstructorArgs({
    @Arg(column = "user_id", javaType = long.class),
    @Arg(column = "movie_id", javaType = long.class),
    @Arg(column = "stars", javaType = int.class)
  })
  List<Signal> ratings(
      @Param("users") Collection<Long> users,
      @Param("last") Profile last,
      @Param("sharedWith") Long sharedWith);
}
