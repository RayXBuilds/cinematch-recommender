package com.cinematch.collection;

import com.cinematch.auth.CurrentAccount;
import com.cinematch.config.SnapshotReads;
import com.cinematch.movie.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class CollectionService {
  private final JdbcTemplate jdbc;
  private final SnapshotReads snapshots;

  public CollectionService(JdbcTemplate jdbc, SnapshotReads snapshots) {
    this.snapshots = snapshots;
    this.jdbc = jdbc;
  }

  public record Shelf(
      String id,
      String name,
      String description,
      Long coverMovieId,
      String coverUrl,
      long movieCount,
      String updatedAt) {}

  public record Item(Movie movie, String note, int position) {}

  public record Page(Shelf collection, List<Item> items, long total, int page, int size) {}

  public record Export(String format, String exportedAt, Shelf collection, List<Item> items) {}

  private static final String SHELF = """
      SELECT c.id AS shelf_id,c.name,c.description,c.cover_movie_id,c.updated_at,
             (SELECT COUNT(*) FROM collection_movies cm WHERE cm.collection_id=c.id) AS movie_count,
             COALESCE((SELECT poster_url FROM movies WHERE id=COALESCE(c.cover_movie_id,
               (SELECT cm.movie_id FROM collection_movies cm WHERE cm.collection_id=c.id
                 ORDER BY cm.position,cm.movie_id LIMIT 1))), '/images/placeholder.svg') AS cover_url
      """;

  private static Shelf shelf(ResultSet row) throws SQLException {
    return new Shelf(
        row.getString("shelf_id"), row.getString("name"), row.getString("description"),
        row.getObject("cover_movie_id", Long.class), row.getString("cover_url"),
        row.getLong("movie_count"), row.getTimestamp("updated_at").toInstant().toString());
  }

  public record Choice(String id, String name) {}

  public List<Choice> choices(String username) {
    return list(username, "SELECT c.id AS shelf_id,c.name",
        (row, index) -> new Choice(row.getString("shelf_id"), row.getString("name")));
  }

  public List<Shelf> list(String username) {
    return list(username, SHELF, (row, index) -> shelf(row));
  }

  private <T> List<T> list(String username, String projection, RowMapper<T> mapper) {
    return jdbc.query(
        projection + " FROM users u LEFT JOIN movie_collections c ON c.user_id=u.id"
            + " WHERE u.username=? ORDER BY c.updated_at DESC,c.id",
        rows -> {
          if (!rows.next()) throw CurrentAccount.missing();
          if (rows.getString("shelf_id") == null) return List.of();
          var result = new ArrayList<T>();
          do {
            result.add(mapper.mapRow(rows, result.size()));
          } while (rows.next());
          return result;
        }, username);
  }

  private static final String OWNED = SHELF
      + " FROM users u LEFT JOIN movie_collections c ON c.user_id=u.id AND c.id=?"
      + " WHERE u.username=?";

  private Shelf require(ResultSet rows, String id) throws SQLException {
    if (!rows.next()) throw CurrentAccount.missing();
    if (!id.equals(rows.getString("shelf_id"))) throw missing();
    return shelf(rows);
  }

  // Callers already hold the owner or collection lock in the write transaction.
  private Shelf updated(long user, String id) {
    return jdbc.queryForObject(
        SHELF + " FROM movie_collections c WHERE c.user_id=? AND c.id=?",
        (row, index) -> shelf(row), user, id);
  }

  private void lock(long user, String id) {
    if (jdbc.queryForList(
            "SELECT id FROM movie_collections WHERE id=? AND user_id=? FOR UPDATE", id, user)
        .isEmpty()) throw missing();
  }

  private ResponseStatusException missing() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "片单不存在");
  }

  private void touch(String id) {
    jdbc.update("UPDATE movie_collections SET updated_at=CURRENT_TIMESTAMP WHERE id=?", id);
  }

  @Transactional
  public Shelf create(String username, String name, String description, List<Long> movies) {
    long user = CurrentAccount.lockId(jdbc, username);
    if (jdbc.queryForObject("SELECT COUNT(*) FROM movie_collections WHERE user_id=?",
        Integer.class, user) >= 50)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "最多创建 50 个自定义片单");
    String id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO movie_collections(id,user_id,name,description) VALUES(?,?,?,?)",
        id,
        user,
        name.strip(),
        description.strip());
    // The new parent is locked by the insert and starts empty.
    if (!movies.isEmpty()) append(id, movies, true);
    return updated(user, id);
  }

  @Transactional
  public Shelf update(long user, String id, String name, String description, Long cover) {
    lock(user, id);
    validateCover(id, cover);
    jdbc.update(
        "UPDATE movie_collections SET"
            + " name=?,description=?,cover_movie_id=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
        name.strip(),
        description.strip(),
        cover,
        id);
    return updated(user, id);
  }

  // An unchanged input keeps the value stored by the other editor. Older clients
  // do not send a baseline and retain the original whole-form behavior.
  private static String merge(String current, String previous, String input) {
    String proposed = input.strip();
    if (previous == null || previous.equals(current) || proposed.equals(current)) return proposed;
    if (previous.equals(proposed)) return current;
    throw new ResponseStatusException(HttpStatus.CONFLICT, "片单资料已在其他页面修改，请核对最新内容");
  }

  @Transactional
  public Shelf details(long user, String id, String name, String description,
      String previousName, String previousDescription) {
    if ((previousName == null) != (previousDescription == null))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请同时提供原名称和原介绍");
    record Text(String name, String description) {}
    var current = jdbc.query(
        "SELECT name,description FROM movie_collections WHERE id=? AND user_id=? FOR UPDATE",
        rows -> {
          if (!rows.next()) throw missing();
          return new Text(rows.getString(1), rows.getString(2));
        }, id, user);
    String title = merge(current.name(), previousName, name);
    String intro = merge(current.description(), previousDescription, description);
    if (!current.name().equals(title) || !current.description().equals(intro))
      jdbc.update(
          "UPDATE movie_collections SET name=?,description=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
          title, intro, id);
    return updated(user, id);
  }

  private void validateCover(String id, Long cover) {
    if (cover != null
        && jdbc.queryForObject(
                "SELECT COUNT(*) FROM collection_movies WHERE collection_id=? AND movie_id=?",
                Long.class,
                id,
                cover)
            == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "封面请选择片单中的电影");
  }

  @Transactional
  public Shelf cover(long user, String id, long movie) {
    lock(user, id);
    validateCover(id, movie);
    jdbc.update("UPDATE movie_collections SET cover_movie_id=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
        movie, id);
    return updated(user, id);
  }

  @Transactional
  public void delete(long user, String id) {
    lock(user, id);
    jdbc.update("DELETE FROM movie_collections WHERE id=?", id);
  }

  public Page page(String username, String id, int page, int size) {
    // Limit both inputs before joining. Materialize the cover and count once and
    // carry the shelf even when the page is empty, all in one statement snapshot.
    return jdbc.query(
        "SELECT s.*,m.*,k.note,k.position FROM (" + OWNED + " LIMIT 1) s"
            + " LEFT JOIN (SELECT collection_id,movie_id,position,note FROM collection_movies"
            + " WHERE collection_id=? ORDER BY position,movie_id LIMIT ? OFFSET ?) k"
            + " ON k.collection_id=s.shelf_id LEFT JOIN movies m ON m.id=k.movie_id"
            + " ORDER BY k.position,k.movie_id",
        rows -> {
          var summary = require(rows, id);
          var items = new ArrayList<Item>();
          do {
            if (rows.getObject("id") == null) break;
            items.add(new Item(MovieRows.read(rows), rows.getString("note"), rows.getInt("position")));
          } while (rows.next());
          return new Page(summary, items, summary.movieCount(), page, size);
        }, id, username, id, size, (page - 1) * size);
  }

  private List<Item> items(String id, int size, int offset) {
    return jdbc.query(
        "SELECT m.*,cm.note,cm.position FROM collection_movies cm JOIN movies m ON m.id=cm.movie_id"
            + " WHERE cm.collection_id=? ORDER BY cm.position,cm.movie_id LIMIT ? OFFSET ?",
        (r, n) -> new Item(MovieRows.read(r), r.getString("note"), r.getInt("position")),
        id,
        size,
        offset);
  }

  public Export export(String username, String id) {
    // Avoid repeating up to 1,000 copies of the metadata in an export.
    return snapshots.read(() -> {
      Shelf summary = jdbc.query(OWNED, rows -> { return require(rows, id); }, id, username);
      return new Export("cinematch.collection.v1", Instant.now().toString(), summary,
          summary.movieCount() == 0 ? List.of() : items(id, 1000, 0));
    });
  }

  @Transactional
  public void add(long user, String id, List<Long> movies) {
    lock(user, id);
    append(id, movies, false);
  }

  private void append(String id, List<Long> movies, boolean creating) {
    Set<Long> added = new LinkedHashSet<>(movies);
    if (added.isEmpty()) return;
    var params = new ArrayList<Object>();
    params.add(id);
    params.addAll(added);
    // Validate the whole request in one pass, preserving input order for the new entries.
    record Membership(long movieId, boolean present) {}
    var matches =
        jdbc.query(
            "SELECT m.id, cm.movie_id FROM movies m LEFT JOIN collection_movies cm"
                + " ON cm.collection_id=? AND cm.movie_id=m.id WHERE m.id IN ("
                + String.join(",", Collections.nCopies(added.size(), "?"))
                + ")",
            (r, n) -> new Membership(r.getLong(1), r.getObject(2) != null),
            params.toArray());
    if (matches.size() != added.size())
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "电影不存在，未修改片单");
    for (var match : matches) if (match.present()) added.remove(match.movieId());
    if (added.isEmpty()) return;

    record Size(int count, int lastPosition) {}
    var size = creating ? new Size(0, 0) : jdbc.queryForObject(
            "SELECT COUNT(*), COALESCE(MAX(position),0) FROM collection_movies WHERE collection_id=?",
            (r, n) -> new Size(r.getInt(1), r.getInt(2)),
            id);
    if (size.count() + added.size() > 1000)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每个自定义片单最多 1000 部电影");
    int position = size.lastPosition();
    var values = new ArrayList<Object>(added.size() * 3);
    for (long movie : added) {
      values.add(id);
      values.add(movie);
      values.add(++position);
    }
    jdbc.update(
        "INSERT INTO collection_movies(collection_id,movie_id,position) VALUES "
            + String.join(",", Collections.nCopies(added.size(), "(?,?,?)")),
        values.toArray());
    if (!creating) touch(id);
  }

  @Transactional
  public void remove(long user, String id, long movie) {
    lock(user, id);
    jdbc.update(
        "UPDATE movie_collections SET cover_movie_id=NULL WHERE id=? AND cover_movie_id=?",
        id,
        movie);
    jdbc.update("DELETE FROM collection_movies WHERE collection_id=? AND movie_id=?", id, movie);
    touch(id);
  }

  @Transactional
  public String note(long user, String id, long movie, String note, String previousNote) {
    // On H2 a joined locking read can return the child value from before the wait.
    // Read the note after acquiring the parent lock. Compare exact text in Java.
    lock(user, id);
    String current = jdbc.query(
        "SELECT note FROM collection_movies WHERE collection_id=? AND movie_id=? FOR UPDATE",
        rows -> {
          if (!rows.next()) throw missing();
          return rows.getString(1);
        }, id, movie);
    String saved = note.strip();
    if (saved.equals(current)) return current;
    // Older clients omit previousNote. An empty string is a real expected value.
    if (previousNote != null && !previousNote.equals(current))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "这条备注已在其他页面修改，请核对最新内容");
    jdbc.update("UPDATE collection_movies SET note=? WHERE collection_id=? AND movie_id=?",
        saved, id, movie);
    touch(id);
    return saved;
  }

  @Transactional
  public void move(long user, String id, long movie, String direction) {
    lock(user, id);
    var positions =
        jdbc.queryForList(
            "SELECT position FROM collection_movies WHERE collection_id=? AND movie_id=? FOR UPDATE",
            Integer.class,
            id,
            movie);
    if (positions.isEmpty()) throw missing();
    int current = positions.getFirst();
    // Removing a movie leaves a gap. Seek the actual neighbor using idx_collection_order.
    String seek =
        direction.equals("up")
            ? "position < ? ORDER BY position DESC, movie_id DESC"
            : "position > ? ORDER BY position, movie_id";
    record Neighbor(long movieId, int position) {}
    var neighbors =
        jdbc.query(
            "SELECT movie_id, position FROM collection_movies WHERE collection_id=? AND "
                + seek
                + " LIMIT 1 FOR UPDATE",
            (r, n) -> new Neighbor(r.getLong(1), r.getInt(2)),
            id,
            current);
    if (neighbors.isEmpty()) return;
    var neighbor = neighbors.getFirst();
    jdbc.update(
        "UPDATE collection_movies SET position=CASE WHEN movie_id=? THEN ? ELSE ? END"
            + " WHERE collection_id=? AND movie_id IN (?,?)",
        movie,
        neighbor.position(),
        current,
        id,
        movie,
        neighbor.movieId());
    touch(id);
  }
}
