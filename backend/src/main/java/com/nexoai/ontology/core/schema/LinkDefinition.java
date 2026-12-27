package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.Cardinality;
import com.nexoai.ontology.core.domain.UnknownProperties;

import java.util.List;
import java.util.UUID;

/** A link type together with the names of the types it connects. {@code properties} describe the link itself. */
public record LinkDefinition(UUID id, String name, String displayName, String description, UUID sourceTypeId, String sourceType,
                             UUID targetTypeId, String targetType, Cardinality cardinality, List<TypeDefinition.Property> properties) {

    /** Whether a source object can have several links of this type. */
    public boolean manyTargets() {
        return cardinality == Cardinality.ONE_TO_MANY || cardinality == Cardinality.MANY_TO_MANY;
    }

    /** Whether a target object can be linked from several sources. */
    public boolean manySources() {
        return cardinality == Cardinality.MANY_TO_ONE || cardinality == Cardinality.MANY_TO_MANY;
    }

    /** For {@link PropertyValidator}: the properties of a link follow the same rules as those of an object. */
    public TypeDefinition asType() {
        return new TypeDefinition(id, name, displayName, description, UnknownProperties.REJECT, 1, properties, null, null);
    }
}
