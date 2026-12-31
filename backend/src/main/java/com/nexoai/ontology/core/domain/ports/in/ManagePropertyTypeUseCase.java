package com.nexoai.ontology.core.domain.ports.in;

import com.nexoai.ontology.core.domain.PropertyType;
import com.nexoai.ontology.core.domain.Sensitivity;

import java.util.UUID;

public interface ManagePropertyTypeUseCase {
    PropertyType addProperty(UUID objectTypeId, RegisterObjectTypeUseCase.PropertyTypeCommand command);
    PropertyType setSensitivity(UUID objectTypeId, UUID propertyId, Sensitivity sensitivity);
    void removeProperty(UUID objectTypeId, UUID propertyId);
}
