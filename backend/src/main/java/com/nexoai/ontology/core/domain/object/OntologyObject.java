package com.nexoai.ontology.core.domain.object;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Getter
@Builder(toBuilder = true)
@AllArgsConstructor
public class OntologyObject {
    private final UUID id;
    private final UUID objectTypeId;
    private final String objectTypeName;
    private final JsonNode properties;
    /** Counts the changes; used to detect concurrent updates. */
    private final long version;
    private final int schemaVersion;
    private final Instant createdAt;
    private final Instant updatedAt;
    /** Names of properties that are missing here, or replaced, because the reader may not see them. */
    @Builder.Default
    private final Set<String> masked = Set.of();
}
