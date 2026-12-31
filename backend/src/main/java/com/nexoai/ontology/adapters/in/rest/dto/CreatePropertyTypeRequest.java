package com.nexoai.ontology.adapters.in.rest.dto;

import jakarta.validation.constraints.Pattern;
import java.util.List;
import com.nexoai.ontology.core.domain.PropertyDataType;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.PropertyTypeCommand;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CreatePropertyTypeRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "^[A-Za-z][A-Za-z0-9_]*$")
        String apiName,
        @NotBlank @Size(max = 255)
        String displayName,
        @NotNull
        PropertyDataType dataType,
        boolean isPrimaryKey,
        boolean isRequired,
        boolean isIndexed,
        String defaultValue,
        String description,
        @Size(max = 200)
        List<@NotBlank @Size(max = 200) String> enumValues,
        /** What a number counts: CHF, %, kg, or a UCUM code. */
        @Size(max = 50)
        String unit,
        Sensitivity sensitivity
) {
    public PropertyTypeCommand toCommand() {
        return new PropertyTypeCommand(apiName, displayName, dataType, isPrimaryKey, isRequired, isIndexed, defaultValue, description, enumValues, unit, sensitivity);
    }
}
