package com.nexoai.ontology.core.cdc;

import java.time.Instant;
import java.util.UUID;

/**
 * Tells clients that something changed, without the data itself: whoever is interested reads the
 * object through the API, where permissions apply.
 */
public record ObjectChangeEvent(String operation, UUID objectId, String objectType, Instant timestamp) {

    public static ObjectChangeEvent of(String operation, UUID objectId, String objectType) {
        return new ObjectChangeEvent(operation, objectId, objectType, Instant.now());
    }
}
