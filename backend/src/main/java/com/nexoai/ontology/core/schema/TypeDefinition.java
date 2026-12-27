package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.UnknownProperties;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** An object type with its properties, as the write and read paths need it. */
public record TypeDefinition(UUID id, String name, String displayName, String description,
                             UnknownProperties unknownProperties, int schemaVersion, List<Property> properties) {

    public record Property(String name, String displayName, PropertyDataType dataType, boolean primaryKey,
                           boolean required, String defaultValue, List<String> enumValues, String description) {}

    public Optional<Property> property(String propertyName) {
        return properties.stream().filter(p -> p.name().equals(propertyName)).findFirst();
    }

    public Property requireProperty(String propertyName) {
        return property(propertyName).orElseThrow(() -> new OntologyException(ErrorCode.VALIDATION_FAILED,
                "Object type " + name + " has no property '" + propertyName + "'"));
    }

    public Optional<Property> primaryKey() {
        return properties.stream().filter(Property::primaryKey).findFirst();
    }
}
