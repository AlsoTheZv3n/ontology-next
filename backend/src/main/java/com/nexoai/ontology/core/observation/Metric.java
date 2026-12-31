package com.nexoai.ontology.core.observation;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.nexoai.ontology.core.domain.Sensitivity;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * What is measured over time, such as revenue or a closing price.
 *
 * @param unit       what the values count, such as % or shares; for money what it refers to, such as "per share"
 * @param monetary   the values are amounts and name their currency
 * @param frequency  of values without a beginning; null if it varies
 * @param objectType the only type of objects that has it; null for any
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Metric(@NotBlank @Pattern(regexp = "[A-Za-z][A-Za-z0-9_]{0,99}") String apiName, @NotBlank @Size(max = 255) String displayName,
                     @Size(max = 2000) String description, @Size(max = 50) String unit, boolean monetary, Frequency frequency, String objectType,
                     Sensitivity sensitivity) {
    public Metric {
        sensitivity = sensitivity == null ? Sensitivity.NONE : sensitivity;
    }
}
