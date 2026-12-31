package com.nexoai.ontology.core.domain.ports.in;

import com.nexoai.ontology.core.domain.ObjectType;
import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.UnknownProperties;

import java.util.List;

public interface RegisterObjectTypeUseCase {

    ObjectType registerObjectType(RegisterObjectTypeCommand command);

    record RegisterObjectTypeCommand(
            String apiName,
            String displayName,
            String description,
            String icon,
            String color,
            UnknownProperties unknownProperties,
            List<PropertyTypeCommand> properties
    ) {}

    record PropertyTypeCommand(
            String apiName,
            String displayName,
            PropertyDataType dataType,
            boolean isPrimaryKey,
            boolean isRequired,
            boolean isIndexed,
            String defaultValue,
            String description,
            List<String> enumValues,
            String unit,
            Sensitivity sensitivity
    ) {
        public PropertyTypeCommand(String apiName, String displayName, PropertyDataType dataType, boolean isPrimaryKey, boolean isRequired,
                                   boolean isIndexed, String defaultValue, String description, List<String> enumValues) {
            this(apiName, displayName, dataType, isPrimaryKey, isRequired, isIndexed, defaultValue, description, enumValues, null, null);
        }
    }
}
