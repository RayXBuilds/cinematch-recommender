package com.cinematch.catalog;

import com.cinematch.movie.Movie;
import jakarta.validation.constraints.*;
import java.util.Arrays;

/** Common metadata contract for the admin form and bundled catalog. */
public record MovieInput(
    @NotBlank @Size(max = 160) String title,
    @NotBlank @Size(max = 200) String originalTitle,
    @Min(1888) @Max(2100) int releaseYear,
    @NotBlank @Size(max = 160) @Pattern(regexp = "[^,]+(,[^,]+)*") String genres,
    @Min(1) @Max(1440) int runtime,
    @DecimalMin("0") @DecimalMax("10") double rating,
    @Min(0) int ratingCount,
    @NotBlank @Size(max = 160) String director,
    @NotBlank @Size(max = 100) String country,
    @NotBlank @Size(max = 6000) String synopsis,
    @NotBlank @Size(max = 1000) @Pattern(regexp = "^(https://[^\\s]+|/images/[a-zA-Z0-9._/-]+)$")
        String posterUrl,
    @NotBlank @Size(max = 1000) @Pattern(regexp = "^(https://[^\\s]+|/images/[a-zA-Z0-9._/-]+)$")
        String backdropUrl,
    boolean featured) {
  public Movie movie(long id) {
    return new Movie(
        id,
        title.strip(),
        originalTitle.strip(),
        releaseYear,
        String.join(",", Arrays.stream(genres.split(",")).map(String::strip).distinct().toList()),
        runtime,
        rating,
        ratingCount,
        director.strip(),
        country.strip(),
        synopsis.strip(),
        posterUrl,
        backdropUrl,
        featured,
        "manual",
        null,
        null,
        null);
  }
}
