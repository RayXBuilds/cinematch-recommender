package com.cinematch.catalog;

import jakarta.validation.Validator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Explicit local-file import. No public HTTP endpoint or new privileged account is needed. */
@Service
public class CatalogImportService {
  private final JdbcTemplate jdbc;
  private final Validator validator;
  private final CatalogRevision revision;

  public CatalogImportService(JdbcTemplate jdbc, Validator validator, CatalogRevision revision) {
    this.jdbc = jdbc;
    this.validator = validator;
    this.revision = revision;
  }

  public record Entry(String sourceId, String sourceUrl, String snapshot, MovieInput movie) {}

  public record Result(int created, int updated, int skipped) {}

  private record Existing(
      long id, String source, boolean listed, boolean featured, String originalTitle,
      String poster, String backdrop) {}

  private static final String LOOKUP =
      "SELECT id,data_source,listed,featured,original_title,poster_url,backdrop_url FROM movies WHERE ";
  private static final RowMapper<Existing> EXISTING =
      (r, n) ->
          new Existing(
              r.getLong("id"), r.getString("data_source"), r.getBoolean("listed"),
              r.getBoolean("featured"), r.getString("original_title"), r.getString("poster_url"),
              r.getString("backdrop_url"));

  @Transactional
  public Result importFile(Path path) throws java.io.IOException {
    if (!Files.isRegularFile(path) || Files.size(path) > 30_000_000)
      throw new IllegalArgumentException("目录文件不存在或超过 30 MB");
    Entry[] rows = JsonMapper.builder().build().readValue(Files.readString(path), Entry[].class);
    if (rows == null || rows.length == 0 || rows.length > 10000)
      throw new IllegalArgumentException("目录条数须在 1–10000 之间");
    Set<String> ids = new HashSet<>();
    for (Entry row : rows) {
      if (row == null
          || row.movie() == null
          || row.sourceId() == null
          || !row.sourceId().matches("[1-9][0-9]{0,19}")
          || !("https://movie.douban.com/subject/" + row.sourceId() + "/").equals(row.sourceUrl())
          || row.snapshot() == null
          || !row.snapshot().matches("[0-9]{4}(-[0-9]{2}-[0-9]{2})?")
          || !ids.add(row.sourceId())
          || !validator.validate(row.movie()).isEmpty())
        throw new IllegalArgumentException("目录字段无效或来源 ID 重复；没有写入数据");
    }
    int created = 0, updated = 0, skipped = 0;
    Set<String> excluded =
        new HashSet<>(jdbc.queryForList("SELECT source_url FROM catalog_exclusions", String.class));
    for (Entry row : rows) {
      if (excluded.contains(row.sourceUrl())) {
        skipped++;
        continue;
      }
      var movie = row.movie();
      var existing = jdbc.query(LOOKUP + "source_url = ?", EXISTING, row.sourceUrl());
      if (existing.isEmpty()) {
        existing =
            jdbc.query(
                LOOKUP + "title = ? AND release_year = ? AND source_url IS NULL",
                EXISTING,
                movie.title(),
                movie.releaseYear());
      }
      if (existing.size() > 1) throw new IllegalArgumentException("电影匹配存在歧义：" + movie.title());
      var old = existing.isEmpty() ? null : existing.getFirst();
      if (old != null && (!old.listed() || "manual".equals(old.source()))) {
        skipped++;
        continue;
      }
      boolean demo = old != null && "demo".equals(old.source());
      List<Object> values =
          new ArrayList<>(
              Arrays.asList(
                  movie.title(),
                  old == null ? movie.originalTitle() : old.originalTitle(),
                  movie.releaseYear(),
                  movie.genres(),
                  movie.runtime(),
                  movie.rating(),
                  movie.ratingCount(),
                  movie.director(),
                  movie.country(),
                  movie.synopsis(),
                  demo ? old.poster() : movie.posterUrl(),
                  demo ? old.backdrop() : movie.backdropUrl(),
                  old != null && old.featured(),
                  "douban",
                  row.sourceId(),
                  row.sourceUrl(),
                  row.snapshot()));
      if (old == null) {
        jdbc.update(
            "INSERT INTO"
                + " movies(title,original_title,release_year,genres,runtime,rating,rating_count,director,country,synopsis,poster_url,backdrop_url,featured,data_source,source_id,source_url,source_snapshot)"
                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            values.toArray());
        created++;
      } else {
        values.add(old.id());
        jdbc.update(
            "UPDATE movies SET"
                + " title=?,original_title=?,release_year=?,genres=?,runtime=?,rating=?,rating_count=?,director=?,country=?,synopsis=?,poster_url=?,backdrop_url=?,featured=?,data_source=?,source_id=?,source_url=?,source_snapshot=?"
                + " WHERE id=?",
            values.toArray());
        updated++;
      }
    }
    if (created + updated > 0) revision.recordChange();
    return new Result(created, updated, skipped);
  }
}
