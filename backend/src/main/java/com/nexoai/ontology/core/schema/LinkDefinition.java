package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.Cardinality;

import java.util.UUID;

/** A link type together with the names of the types it connects. */
public record LinkDefinition(UUID id, String name, String displayName, UUID sourceTypeId, String sourceType,
                             UUID targetTypeId, String targetType, Cardinality cardinality) {

    /** Whether a source object can have several links of this type. */
    public boolean manyTargets() {
        return cardinality == Cardinality.ONE_TO_MANY || cardinality == Cardinality.MANY_TO_MANY;
    }

    /** Whether a target object can be linked from several sources. */
    public boolean manySources() {
        return cardinality == Cardinality.MANY_TO_ONE || cardinality == Cardinality.MANY_TO_MANY;
    }
}
