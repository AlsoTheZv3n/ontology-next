package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.DataProfile;
import com.nexoai.ontology.core.access.DataProfile.Rules;
import com.nexoai.ontology.core.access.DataProfileService;
import com.nexoai.ontology.core.access.DataProfileService.Emergency;
import com.nexoai.ontology.core.access.DataProfileService.Listed;
import com.nexoai.ontology.core.access.DataProfileService.Mine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Who may see which data, see docs/adr/0007-data-profiles.md. */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class DataProfileController {

    public record ProfileRequest(@NotBlank @Size(max = 100) String name, @Size(max = 2000) String description, @NotNull Rules rules) {}

    /** @param profileId null for none */
    public record Assignment(UUID profileId) {}

    /** @param minutes 60 if left out, 240 at most */
    public record EmergencyRequest(@NotBlank @Size(max = 500) String reason, Integer minutes) {}

    private final DataProfileService profiles;

    @GetMapping("/data-profiles")
    @PreAuthorize("hasAuthority('users:manage')")
    public List<Listed> list() {
        return profiles.all();
    }

    @PostMapping("/data-profiles")
    @PreAuthorize("hasAuthority('privacy:manage')")
    @ResponseStatus(HttpStatus.CREATED)
    public DataProfile create(@Valid @RequestBody ProfileRequest r) {
        return profiles.create(r.name(), r.description(), r.rules());
    }

    @PutMapping("/data-profiles/{id}")
    @PreAuthorize("hasAuthority('privacy:manage')")
    public DataProfile update(@PathVariable UUID id, @Valid @RequestBody ProfileRequest r) {
        return profiles.update(id, r.name(), r.description(), r.rules());
    }

    @DeleteMapping("/data-profiles/{id}")
    @PreAuthorize("hasAuthority('privacy:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        profiles.delete(id);
    }

    /** For everybody who has no profile of their own. */
    @PutMapping("/settings/default-data-profile")
    @PreAuthorize("hasAuthority('privacy:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setDefault(@RequestBody Assignment a) {
        profiles.setDefault(a.profileId());
    }

    @PutMapping("/users/{id}/data-profile")
    @PreAuthorize("hasAuthority('privacy:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void assignToUser(@PathVariable UUID id, @RequestBody Assignment a) {
        profiles.assignToUser(id, a.profileId());
    }

    @PutMapping("/api-keys/{id}/data-profile")
    @PreAuthorize("hasAuthority('privacy:manage')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void assignToKey(@PathVariable UUID id, @RequestBody Assignment a) {
        profiles.assignToKey(id, a.profileId());
    }

    /** What applies to the caller. */
    @GetMapping("/me/data-profile")
    @PreAuthorize("isAuthenticated()")
    public Mine mine() {
        return profiles.mine();
    }

    /** Lifts the restrictions of the caller for some time. Owners are notified. */
    @PostMapping("/me/emergency-access")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.CREATED)
    public Emergency begin(@Valid @RequestBody EmergencyRequest r) {
        return profiles.begin(r.reason(), r.minutes());
    }

    @DeleteMapping("/me/emergency-access")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void end() {
        profiles.end();
    }

    @GetMapping("/access-log/emergencies")
    @PreAuthorize("hasAuthority('access-log:read')")
    public List<Emergency> emergencies(@RequestParam(defaultValue = "100") int limit) {
        return profiles.emergencies(limit);
    }
}
