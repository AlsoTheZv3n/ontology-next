package com.nexoai.ontology.core.schema;

import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.UnknownProperties;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * An object type with its properties, as the write and read paths need it.
 *
 * @param matchRules null if the type has none of its own
 * @param lifecycle  null if objects can be changed from every state to every other
 */
public record TypeDefinition(UUID id, String name, String displayName, String description,
                             UnknownProperties unknownProperties, int schemaVersion, List<Property> properties,
                             MatchRules matchRules, Lifecycle lifecycle) {

    /**
     * @param unit    what a number counts, such as CHF, % or a UCUM code; may be null
     * @param formula calculates the value from the other properties; null if it is entered or delivered
     */
    public record Property(String name, String displayName, PropertyDataType dataType, boolean primaryKey, boolean required,
                           String defaultValue, List<String> enumValues, String description, String unit, Sensitivity sensitivity,
                           String formula) {
        public Property {
            enumValues = enumValues == null ? List.of() : enumValues;
            sensitivity = sensitivity == null ? Sensitivity.NONE : sensitivity;
        }
    }

    public Optional<Property> property(String propertyName) {
        return properties.stream().filter(p -> p.name().equals(propertyName)).findFirst();
    }

    public Property requireProperty(String propertyName) {
        return property(propertyName).orElseThrow(() -> new OntologyException(ErrorCode.VALIDATION_FAILED,
                "Object type " + name + " has no property '" + propertyName + "'"));
    }

    /** Whether its objects say something about the health of people. */
    public boolean clinical() {
        return properties.stream().anyMatch(p -> p.sensitivity() == Sensitivity.CLINICAL);
    }

    public Optional<Property> primaryKey() {
        return properties.stream().filter(Property::primaryKey).findFirst();
    }
}
