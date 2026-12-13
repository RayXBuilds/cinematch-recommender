package com.cinematch.library;

import com.cinematch.library.LibraryQueries.Page;
import com.cinematch.library.LibraryQueries.Summary;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/me")
public class LibraryQueryController {
  private final LibraryQueries library;

  public LibraryQueryController(LibraryQueries library) {
    this.library = library;
  }

  @GetMapping("/library/state")
  public LibraryService.Snapshot state(Principal p) {
    return library.state(p.getName());
  }

  @GetMapping("/reviews/{movie}")
  public ResponseEntity<LibraryMapper.Review> review(Principal p, @PathVariable long movie) {
    var review = library.review(p.getName(), movie);
    return ResponseEntity.ok().header("X-Review-Version", review.version()).body(review);
  }

  @GetMapping("/library/page")
  public Page page(
      Principal p,
      @RequestParam(defaultValue = "ALL") String tab,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "recent") String sort,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "24") int size) {
    if (!Set.of("ALL", "WATCHLIST", "WATCHED", "RATED").contains(tab)
        || !Set.of("recent", "rating", "title").contains(sort)
        || q.length() > 100
        || page < 1
        || page > 10000
        || size < 1
        || size > 48) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "片单筛选参数无效");
    return library.page(p.getName(), tab, q.strip(), sort, page, size);
  }

  @GetMapping("/library/summary")
  public Summary summary(Principal p) {
    return library.summary(p.getName());
  }
}
