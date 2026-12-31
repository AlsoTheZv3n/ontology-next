package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.adapters.in.graphql.ObjectView;
import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.PushService;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Objects and links over REST. Searching and traversing is done through GraphQL. */
@RestController
@RequiredArgsConstructor
public class ObjectController {

    private final ObjectWriter writer;
    private final ObjectReader reader;
    private final LinkService links;
    private final DataSourceStore sources;
    private final PushService push;

    public record CreateObject(@NotBlank String objectType, @NotNull JsonNode properties) {}

    public record LinkRequest(@NotBlank String linkType, @NotNull UUID sourceId, @NotNull UUID targetId, JsonNode properties) {}

    @PostMapping("/api/v1/objects")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.CREATED)
    public ObjectView create(@Valid @RequestBody CreateObject body) {
        reader.requireWrite(body.objectType(), null, body.properties());
        return ObjectView.of(reader.shown("create", writer.create(body.objectType(), body.properties(), ChangeSource.USER)));
    }

    /**
     * Creates or updates an object by the id it has in another system.
     *
     * @param source     name of a data source of type PUSH; without one, the ids are common to all callers that leave it out
     * @param properties the whole record; what was there before and is missing now is removed
     */
    @PutMapping("/api/v1/objects")
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView upsert(@RequestParam String objectType, @RequestParam String externalId, @RequestParam(required = false) String source,
                             @RequestBody JsonNode properties) {
        reader.requireBulkWrite(Map.of(objectType, Set.copyOf(properties.propertyNames())));
        DataSource from = push.source(source, null);
        return ObjectView.of(reader.shown("change", writer.upsert(objectType, from == null ? null : from.id(), new SourceRecord(externalId, properties),
                from == null ? ChangeSource.USER : ChangeSource.connector(from.id(), from.apiName()))));
    }

    /** Finds an object by the id it has in another system. */
    @GetMapping("/api/v1/objects")
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectView find(@RequestParam String objectType, @RequestParam String externalId, @RequestParam(required = false) String source) {
        UUID sourceId = source == null ? null : sources.byName(source).orElseThrow(() -> OntologyException.notFound("Data source", source)).id();
        return ObjectView.of(reader.byExternalId(objectType, sourceId, externalId));
    }

    @GetMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectView get(@PathVariable UUID id) {
        return ObjectView.of(reader.get(id));
    }

    /** Changes the given properties; null removes one. Answers 409 if {@code expectedVersion} is outdated. */
    @PatchMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    public ObjectView update(@PathVariable UUID id, @RequestParam(required = false) Long expectedVersion,
                             @RequestBody JsonNode properties) {
        reader.requireWrite(null, id, properties);
        return ObjectView.of(reader.shown("change", writer.update(id, properties, expectedVersion, ChangeSource.USER)));
    }

    @DeleteMapping("/api/v1/objects/{id}")
    @PreAuthorize("hasAuthority('objects:delete')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, @RequestParam(required = false) Long expectedVersion) {
        reader.requireWrite(null, id, List.of());
        writer.delete(id, expectedVersion, ChangeSource.USER);
    }

    @PostMapping("/api/v1/links")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.CREATED)
    public LinkService.Link link(@Valid @RequestBody LinkRequest body) {
        reader.requireWrite(null, body.sourceId(), List.of());
        reader.requireVisible(body.targetId());
        return links.create(body.linkType(), body.sourceId(), body.targetId(), body.properties(), ChangeSource.USER);
    }

    /** Changes the given properties of a link; null removes one. */
    @PatchMapping("/api/v1/links/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    public LinkService.Link updateLink(@PathVariable UUID id, @RequestBody JsonNode properties) {
        requireLink(id);
        return links.update(id, properties, ChangeSource.USER);
    }

    @DeleteMapping("/api/v1/links/{id}")
    @PreAuthorize("hasAuthority('objects:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unlink(@PathVariable UUID id) {
        requireLink(id);
        links.delete(id, ChangeSource.USER);
    }

    private void requireLink(UUID id) {
        LinkService.Link link = links.get(id);
        reader.requireWrite(null, link.sourceId(), List.of());
        reader.requireVisible(link.targetId());
    }
}
