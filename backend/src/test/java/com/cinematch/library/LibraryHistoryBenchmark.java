package com.cinematch.library;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.*;
import java.util.*;
import java.util.stream.LongStream;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

/** Manual JDBC comparison: bash scripts/mvn.sh -Dtest=LibraryHistoryBenchmark test */
class LibraryHistoryBenchmark {
  private static final int WARMUP = 16, SAMPLES = 51;
  private static final String PREVIOUS =
      "SELECT " + LibraryMapper.MovieMapperColumns.PREFIXED
          + " FROM movies m WHERE EXISTS (SELECT 1 FROM library_entries l WHERE l.movie_id=m.id"
          + " AND l.user_id=?) OR EXISTS (SELECT 1 FROM reviews r WHERE r.movie_id=m.id AND r.user_id=?)";

  @Test
  void compareHistoryQueries() throws SQLException {
    var config = new Configuration();
    config.addMapper(LibraryMapper.class);
    String current = config.getMappedStatement(LibraryMapper.class.getName() + ".preferenceMovies")
        .getBoundSql(1L).getSql();
    // The same account is read repeatedly. Disable H2 result reuse even for prepared statements.
    String url = "jdbc:h2:mem:;MODE=MySQL;DATABASE_TO_LOWER=TRUE;QUERY_CACHE_SIZE=0;OPTIMIZE_REUSE_RESULTS=FALSE";
    for (int size : new int[] {923, 20000}) {
      try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
        seed(sql, size);
        try (var before = db.prepareStatement(PREVIOUS); var after = db.prepareStatement(current)) {
          compare(size, 1, List.of(), before, after);
          compare(size, 2, List.of(1L, size / 2L, size - 1L, (long) size), before, after);
          compare(size, 3, LongStream.rangeClosed(1, 60).map(i -> i * 13).boxed().toList(), before, after);
        }
      }
    }
  }

  private static void compare(int size, long user, List<Long> expected, PreparedStatement... queries)
      throws SQLException {
    long[][] nanos = new long[2][SAMPLES];
    for (int i = -WARMUP; i < SAMPLES; i++) {
      for (int offset = 0; offset < 2; offset++) {
        int k = (i + offset) & 1; // Alternate which statement runs first.
        var query = queries[k];
        var ids = new ArrayList<Long>();
        long start = System.nanoTime();
        query.setLong(1, user);
        query.setLong(2, user);
        try (var rows = query.executeQuery()) {
          int columns = rows.getMetaData().getColumnCount();
          while (rows.next()) {
            ids.add(rows.getLong(1));
            for (int col = 2; col <= columns; col++) rows.getObject(col);
          }
        }
        if (i >= 0) nanos[k][i] = System.nanoTime() - start;
        if (k == 0) ids.sort(null); // Only the current query guarantees order.
        assertEquals(expected, ids);
      }
    }
    for (int k = 0; k < 2; k++) {
      var times = nanos[k];
      Arrays.sort(times);
      System.out.printf(Locale.ROOT, "movies=%d history=%d %s p50=%.3f us p95=%.3f us%n",
          size, expected.size(), k == 0 ? "previous" : "current", times[SAMPLES / 2] / 1000.,
          times[(int) Math.ceil(.95 * SAMPLES) - 1] / 1000.);
    }
  }

  private static void seed(Statement sql, int size) throws SQLException {
    for (String script : List.of("V1__schema", "V4__catalog_provenance", "V5__personal_center",
        "V8__catalog_visibility"))
      sql.execute("RUNSCRIPT FROM 'classpath:db/migration/" + script + ".sql'");
    // Movie 1 is unlisted. The library and review sets share 1 film for user 2 and 20 for user 3.
    sql.execute("""
        INSERT INTO movies(id,title,original_title,release_year,genres,runtime,rating,rating_count,
            director,country,synopsis,poster_url,backdrop_url,listed)
        SELECT x,CONCAT('film',x),'original',2020,'剧情',120,8.4,555,'director','country',
            REPEAT('0123456789',20),'poster','backdrop',x<>1 FROM SYSTEM_RANGE(1,%d) t(x);
        INSERT INTO users(id,username,display_name,password_hash)
            SELECT x,CONCAT('user',x),'test','x' FROM SYSTEM_RANGE(1,103) t(x);
        INSERT INTO library_entries(user_id,movie_id,status)
            VALUES (2,1,'WATCHLIST'), (2,%d,'WATCHED'), (2,%d,'WATCHLIST');
        INSERT INTO reviews(user_id,movie_id,stars) VALUES (2,1,5), (2,%d,4);
        INSERT INTO library_entries(user_id,movie_id,status)
            SELECT 3,x*13,'WATCHLIST' FROM SYSTEM_RANGE(1,40) t(x);
        INSERT INTO reviews(user_id,movie_id,stars) SELECT 3,x*13,5 FROM SYSTEM_RANGE(21,60) t(x);
        INSERT INTO library_entries(user_id,movie_id,status)
            SELECT id,1+MOD(x+19*id,%d),'WATCHLIST' FROM users CROSS JOIN SYSTEM_RANGE(1,50) t(x) WHERE id>3;
        INSERT INTO reviews(user_id,movie_id,stars)
            SELECT id,1+MOD(x+19*id,%d),4 FROM users CROSS JOIN SYSTEM_RANGE(26,75) t(x) WHERE id>3;
        ANALYZE
        """.formatted(size, size / 2, size - 1, size, size, size));
  }
}
