package com.cinematch.catalog;

import java.io.IOException;
import java.util.Set;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

/** Filter choices shared with Vue at build time. */
public final class MovieGenres {
  private MovieGenres() {}

  public static final Set<String> ALL;

  static {
    try (var input = new ClassPathResource("movie-genres.json").getInputStream()) {
      ALL = Set.of(JsonMapper.builder().build().readValue(input, String[].class));
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }
}
