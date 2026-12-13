package com.cinematch.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.security.Principal;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/me/profile")
public class ProfileController {
  private final ProfileService profiles;

  public ProfileController(ProfileService profiles) {
    this.profiles = profiles;
  }

  @GetMapping
  public ProfileMapper.Profile get(Principal principal) {
    return profiles.get(principal.getName());
  }

  @PutMapping
  public ProfileMapper.Profile save(Principal principal, @Valid @RequestBody Input input) {
    return profiles.save(principal.getName(), input.displayName(), input.bio(),
        input.preferredGenres(), input.previous());
  }

  public record Input(
      @NotBlank @Size(max = 40) String displayName,
      @NotNull @Size(max = 280) String bio,
      @NotNull @Size(max = 8) List<@NotBlank String> preferredGenres,
      @Valid ProfileService.Original previous) {}
}
