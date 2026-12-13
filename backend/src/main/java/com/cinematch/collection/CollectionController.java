package com.cinematch.collection;

import com.cinematch.auth.CurrentAccount;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/me/collections")
public class CollectionController {
  private final CurrentAccount currentAccount;
  private final CollectionService service;

  public CollectionController(CurrentAccount currentAccount, CollectionService service) {
    this.currentAccount = currentAccount;
    this.service = service;
  }

  public record Input(
      @NotBlank @Size(max = 80) String name,
      @NotNull @Size(max = 1000) String description,
      @Positive Long coverMovieId) {}

  public record Movies(@NotEmpty @Size(max = 100) List<@NotNull @Positive Long> movieIds) {}

  public record Note(
      @NotNull @Size(max = 1000) String note, @Size(max = 1000) String previousNote) {}

  public record Move(@NotNull @Pattern(regexp = "up|down") String direction) {}

  private Map<String, String> ok() {
    return Map.of("message", "片单已更新");
  }

  @GetMapping
  public List<CollectionService.Shelf> list(Principal p) {
    return service.list(p.getName());
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public CollectionService.Shelf create(Principal p, @Valid @RequestBody Input in) {
    return service.create(p.getName(), in.name(), in.description(), List.of());
  }

  @GetMapping("/choices")
  public List<CollectionService.Choice> choices(Principal p) {
    return service.choices(p.getName());
  }

  public record CreateWithMovies(
      @NotBlank @Size(max = 80) String name,
      @NotEmpty @Size(max = 100) List<@NotNull @Positive Long> movieIds) {}

  @PostMapping("/with-movies")
  @ResponseStatus(HttpStatus.CREATED)
  public CollectionService.Shelf createWithMovies(
      Principal p, @Valid @RequestBody CreateWithMovies in) {
    return service.create(p.getName(), in.name(), "", in.movieIds());
  }

  @PutMapping("/{id}")
  public CollectionService.Shelf update(
      Principal p, @PathVariable String id, @Valid @RequestBody Input in) {
    return service.update(currentAccount.id(p), id, in.name(), in.description(), in.coverMovieId());
  }

  public record Details(
      @NotBlank @Size(max = 80) String name,
      @NotNull @Size(max = 1000) String description,
      @Size(max = 80) String previousName,
      @Size(max = 1000) String previousDescription) {}

  @PutMapping("/{id}/details")
  public CollectionService.Shelf details(
      Principal p, @PathVariable String id, @Valid @RequestBody Details in) {
    return service.details(currentAccount.id(p), id, in.name(), in.description(),
        in.previousName(), in.previousDescription());
  }

  public record Cover(@Positive long movieId) {}

  @PutMapping("/{id}/cover")
  public CollectionService.Shelf cover(
      Principal p, @PathVariable String id, @Valid @RequestBody Cover in) {
    return service.cover(currentAccount.id(p), id, in.movieId());
  }

  @DeleteMapping("/{id}")
  public Map<String, String> delete(Principal p, @PathVariable String id) {
    service.delete(currentAccount.id(p), id);
    return ok();
  }

  @GetMapping("/{id}")
  public CollectionService.Page page(
      Principal p,
      @PathVariable String id,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "24") int size) {
    if (page < 1 || page > 10000 || size < 1 || size > 48)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数无效");
    return service.page(p.getName(), id, page, size);
  }

  @GetMapping("/{id}/export")
  public CollectionService.Export export(Principal p, @PathVariable String id) {
    return service.export(p.getName(), id);
  }

  @PostMapping("/{id}/movies")
  public Map<String, String> add(
      Principal p, @PathVariable String id, @Valid @RequestBody Movies in) {
    service.add(currentAccount.id(p), id, in.movieIds());
    return ok();
  }

  @DeleteMapping("/{id}/movies/{movie}")
  public Map<String, String> remove(
      Principal p, @PathVariable String id, @PathVariable long movie) {
    service.remove(currentAccount.id(p), id, movie);
    return ok();
  }

  @PutMapping("/{id}/movies/{movie}")
  public Map<String, String> note(
      Principal p, @PathVariable String id, @PathVariable long movie, @Valid @RequestBody Note in) {
    String saved = service.note(currentAccount.id(p), id, movie, in.note(), in.previousNote());
    return Map.of("message", "片单已更新", "note", saved);
  }

  @PostMapping("/{id}/movies/{movie}/move")
  public Map<String, String> move(
      Principal p, @PathVariable String id, @PathVariable long movie, @Valid @RequestBody Move in) {
    service.move(currentAccount.id(p), id, movie, in.direction());
    return ok();
  }
}
