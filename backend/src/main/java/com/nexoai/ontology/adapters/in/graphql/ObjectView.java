package com.nexoai.ontology.adapters.in.graphql;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/** An object as clients see it, in GraphQL and REST. */
public record ObjectView(UUID id, String objectType, JsonNode properties, long version, Instant createdAt,
                         Instant updatedAt) {

    public static ObjectView of(OntologyObject object) {
        return new ObjectView(object.getId(), object.getObjectTypeName(), object.getProperties(), object.getVersion(),
                object.getCreatedAt(), object.getUpdatedAt());
    }
}
