package com.nexoai.ontology.adapters.in.graphql;

import org.springframework.security.access.prepost.PreAuthorize;
import com.nexoai.ontology.adapters.out.persistence.repository.JpaObjectTypeRepository;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.versioning.ObjectHistoryService;
import com.nexoai.ontology.core.versioning.SchemaVersioningService;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.util.*;

@Controller
@RequiredArgsConstructor
public class VersioningQueryResolver {

    private final SchemaVersioningService schemaVersioningService;
    private final ObjectHistoryService objectHistoryService;
    private final JpaObjectTypeRepository objectTypeRepository;

    @QueryMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Map<String, Object>> getSchemaVersions(@Argument String objectTypeApiName) {
        UUID objectTypeId = objectTypeRepository.findByIsActiveTrue().stream()
                .filter(ot -> ot.getApiName().equals(objectTypeApiName))
                .findFirst()
                .map(ot -> ot.getId())
                .orElseThrow(() -> OntologyException.notFound("ObjectType", objectTypeApiName));

        return schemaVersioningService.getSchemaVersions(objectTypeId);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public List<Map<String, Object>> getObjectHistory(@Argument String objectId, @Argument Integer limit) {
        int lim = limit != null ? limit : 20;
        return objectHistoryService.getObjectHistory(UUID.fromString(objectId), lim);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public Map<String, Object> getObjectAsOf(@Argument String objectId, @Argument String asOf) {
        Instant timestamp = Instant.parse(asOf);
        return objectHistoryService.getObjectAsOf(UUID.fromString(objectId), timestamp);
    }

    @QueryMapping
    @PreAuthorize("hasAuthority('objects:read')")
    public Map<String, Object> diffObject(@Argument String objectId,
                                           @Argument String from, @Argument String to) {
        return objectHistoryService.diffObject(
                UUID.fromString(objectId), Instant.parse(from), Instant.parse(to));
    }
}
