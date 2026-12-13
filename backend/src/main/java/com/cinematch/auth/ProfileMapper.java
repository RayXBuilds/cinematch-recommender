package com.cinematch.auth;

import java.time.LocalDateTime;
import org.apache.ibatis.annotations.*;

@Mapper
public interface ProfileMapper {
  record Profile(String displayName, String bio, String preferredGenres, LocalDateTime joinedAt,
      boolean recommendationTracking) {}

  @Select(
      "SELECT u.display_name, COALESCE(p.bio, '') AS bio, COALESCE(p.preferred_genres, '') AS"
          + " preferred_genres, u.created_at AS joined_at,"
          + " COALESCE(p.recommendation_tracking, TRUE) AS recommendation_tracking"
          + " FROM users u LEFT JOIN user_profiles p ON"
          + " u.id=p.user_id WHERE u.username=#{username}")
  Profile find(String username);

  record Preferences(String preferredGenres, boolean tracking) {}

  record RankingAccount(long id, String preferredGenres, boolean tracking, boolean hasActivity) {}

  // One statement is a complete snapshot for an account with no movie interactions.
  @Select("""
      SELECT u.id, COALESCE(p.preferred_genres, '') AS preferred_genres,
             COALESCE(p.recommendation_tracking, TRUE) AS tracking,
             (EXISTS (SELECT 1 FROM reviews WHERE user_id=u.id)
              OR EXISTS (SELECT 1 FROM library_entries WHERE user_id=u.id)
              OR EXISTS (SELECT 1 FROM recommendation_feedback WHERE user_id=u.id)) AS has_activity
        FROM users u LEFT JOIN user_profiles p ON p.user_id=u.id
       WHERE u.username=#{username}
      """)
  RankingAccount rankingAccount(String username);

  @Update("UPDATE users SET display_name=#{name} WHERE id=#{id}")
  void rename(@Param("id") long id, @Param("name") String name);

  @Insert(
      "INSERT INTO user_profiles(user_id,bio,preferred_genres) VALUES(#{id},#{bio},#{genres}) ON"
          + " DUPLICATE KEY UPDATE bio=#{bio}, preferred_genres=#{genres}")
  void save(@Param("id") long id, @Param("bio") String bio, @Param("genres") String genres);
}
