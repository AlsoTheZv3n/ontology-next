package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.adapters.in.graphql.ObjectView;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Objects and links over REST. Searching and traversing is done through GraphQL. */
@RestController
@RequiredArgsConstructor
public class ObjectController {

    private final ObjectWriter writer;
    private final ObjectStore objects;
    private final LinkService links;

    public record CreateObject(@NotBlank String objectType, @NotNull JsonNode properties) {}

    public record LinkRequest(@NotBlank String linkType, @NotNull UUID sourceId, @NotNull UUID targetId, JsonNode properties) {}

    @PostMapping("/api/v1/objects")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.CREATED)
    public ObjectView create(@Valid @RequestBody CreateObject body) {
        return ObjectView.of(writer.create(body.objectType(), body.properties(), ChangeSource.USER));
    }

    @GetMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectView get(@PathVariable UUID id) {
        return ObjectView.of(objects.get(id));
    }

    /** Changes the given properties; null removes one. Answers 409 if {@code expectedVersion} is outdated. */
    @PatchMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView update(@PathVariable UUID id, @RequestParam(required = false) Long expectedVersion,
                             @RequestBody JsonNode properties) {
        return ObjectView.of(writer.update(id, properties, expectedVersion, ChangeSource.USER));
    }

    @DeleteMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:delete')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, @RequestParam(required = false) Long expectedVersion) {
        writer.delete(id, expectedVersion, ChangeSource.USER);
    }

    @PostMapping("/api/v1/links")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.CREATED)
    public LinkService.Link link(@Valid @RequestBody LinkRequest body) {
        return links.create(body.linkType(), body.sourceId(), body.targetId(), body.properties(), ChangeSource.USER);
    }

    /** Changes the given properties of a link; null removes one. */
    @PatchMapping("/api/v1/links/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    public LinkService.Link updateLink(@PathVariable UUID id, @RequestBody JsonNode properties) {
        return links.update(id, properties, ChangeSource.USER);
    }

    @DeleteMapping("/api/v1/links/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unlink(@PathVariable UUID id) {
        links.delete(id, ChangeSource.USER);
    }
}
