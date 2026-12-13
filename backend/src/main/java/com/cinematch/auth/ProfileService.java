package com.cinematch.auth;

import com.cinematch.catalog.MovieGenres;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProfileService {
  private final JdbcTemplate jdbc;
  private final ProfileMapper profiles;

  public ProfileService(JdbcTemplate jdbc, ProfileMapper profiles) {
    this.jdbc = jdbc;
    this.profiles = profiles;
  }

  public ProfileMapper.Profile get(String username) {
    var profile = profiles.find(username);
    if (profile == null) throw CurrentAccount.missing();
    return profile;
  }

  // Only the three editable fields participate. Tracking has its own write path.
  public record Original(
      @NotBlank @Size(max = 40) String displayName,
      @NotNull @Size(max = 280) String bio,
      @NotNull @Size(max = 160) String preferredGenres) {}

  private static String merge(String current, String original, String proposed) {
    if (original == null || current.equals(original) || current.equals(proposed)) return proposed;
    if (original.equals(proposed)) return current;
    throw new ResponseStatusException(HttpStatus.CONFLICT, "个人资料已在其他页面修改，请核对最新内容");
  }

  @Transactional
  public ProfileMapper.Profile save(
      String username, String displayName, String bio, List<String> genres, Original original) {
    if (!MovieGenres.ALL.containsAll(genres))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的电影类型");
    // Lock before the first snapshot read, including when no user_profiles row exists yet.
    long id = CurrentAccount.lockId(jdbc, username);
    var current = get(username);
    String name = merge(current.displayName(),
        original == null ? null : original.displayName(), displayName.strip());
    String text = merge(current.bio(), original == null ? null : original.bio(), bio.strip());
    String preferences = merge(current.preferredGenres(),
        original == null ? null : original.preferredGenres(),
        String.join(",", new LinkedHashSet<>(genres)));

    if (!current.displayName().equals(name)) profiles.rename(id, name);
    if (!current.bio().equals(text) || !current.preferredGenres().equals(preferences))
      profiles.save(id, text, preferences);
    return new ProfileMapper.Profile(
        name, text, preferences, current.joinedAt(), current.recommendationTracking());
  }
}
