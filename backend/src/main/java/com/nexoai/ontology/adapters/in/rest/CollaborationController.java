package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.collab.CollaborationService;
import com.nexoai.ontology.core.collab.CollaborationService.Comment;
import com.nexoai.ontology.core.collab.CollaborationService.SavedSearch;
import com.nexoai.ontology.core.tenant.TenantContext;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CollaborationController {

    public record CommentRequest(@NotBlank @Size(max = 10_000) String content) {}

    public record SearchRequest(@NotBlank @Size(max = 255) String name, @NotNull JsonNode query, boolean shared) {}

    private final CollaborationService service;
    private final ObjectReader reader;

    @PostMapping("/objects/{objectId}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('comments:write')")
    public Comment comment(@PathVariable UUID objectId, @Valid @RequestBody CommentRequest r) {
        reader.requireVisible(objectId);
        return service.comment(objectId, TenantContext.getCurrentUser(), r.content());
    }

    @GetMapping("/objects/{objectId}/comments")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<Comment> comments(@PathVariable UUID objectId) {
        return reader.comments(objectId);
    }

    /** From now on the user is informed about new comments. */
    @PutMapping("/objects/{objectId}/watch")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('objects:read')")
    public void watch(@PathVariable UUID objectId) {
        reader.requireVisible(objectId);
        service.watch(objectId, TenantContext.getCurrentUser(), true);
    }

    @DeleteMapping("/objects/{objectId}/watch")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('objects:read')")
    public void unwatch(@PathVariable UUID objectId) {
        service.watch(objectId, TenantContext.getCurrentUser(), false);
    }

    @GetMapping("/objects/{objectId}/watchers")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<String> watchers(@PathVariable UUID objectId) {
        reader.requireVisible(objectId);
        return service.watchers(objectId);
    }

    @PostMapping("/saved-searches")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('objects:read')")
    public SavedSearch saveSearch(@Valid @RequestBody SearchRequest r) {
        return service.saveSearch(TenantContext.getCurrentUser(), r.name(), r.query(), r.shared());
    }

    @GetMapping("/saved-searches")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<SavedSearch> savedSearches() {
        return service.savedSearches(TenantContext.getCurrentUser());
    }

    @DeleteMapping("/saved-searches/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('objects:read')")
    public void deleteSearch(@PathVariable UUID id) {
        service.deleteSearch(id, TenantContext.getCurrentUser());
    }
}
