package com.cinematch.library;

import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface LibraryBatchMapper {
  String IDS =
      "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>";

  @Select("<script>SELECT COUNT(*) FROM movies WHERE id IN " + IDS + "</script>")
  int countMovies(@Param("ids") Collection<Long> ids);

  @Select("<script>SELECT movie_id,status FROM library_entries WHERE user_id=#{user}"
      + " AND movie_id IN " + IDS + " ORDER BY movie_id FOR UPDATE</script>")
  List<LibraryMapper.Entry> lockEntries(
      @Param("user") long user, @Param("ids") Collection<Long> ids);

  @Insert(
      "<script>INSERT INTO library_entries(user_id,movie_id,status) VALUES "
          + "<foreach collection='ids' item='id' separator=','>(#{user},#{id},#{status})</foreach>"
          + " ON DUPLICATE KEY UPDATE status=#{status}, updated_at=CURRENT_TIMESTAMP</script>")
  void save(
      @Param("user") long user,
      @Param("ids") Collection<Long> ids,
      @Param("status") String status);

  @Delete(
      "<script>DELETE FROM library_entries WHERE user_id=#{user} AND movie_id IN "
          + IDS
          + "</script>")
  void remove(@Param("user") long user, @Param("ids") Collection<Long> ids);
}
