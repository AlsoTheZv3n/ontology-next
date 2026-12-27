package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.versioning.ObjectHistoryService;
import com.nexoai.ontology.core.versioning.SchemaVersioningService;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class VersioningQueryResolver {

    private final SchemaVersioningService versions;
    private final ObjectHistoryService history;
    private final SchemaCatalog schema;

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Map<String, Object>> getSchemaVersions(@Argument String objectTypeApiName) {
        return versions.getSchemaVersions(schema.type(objectTypeApiName).id());
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<ObjectHistoryService.Entry> getObjectHistory(@Argument UUID objectId, @Argument Integer limit) {
        return history.history(objectId, limit);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectView getObjectAsOf(@Argument UUID objectId, @Argument Instant asOf) {
        return history.asOf(objectId, asOf).map(ObjectView::of).orElse(null);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public ObjectHistoryService.Difference diffObject(@Argument UUID objectId, @Argument Instant from, @Argument Instant to) {
        return history.difference(objectId, from, to);
    }
}
