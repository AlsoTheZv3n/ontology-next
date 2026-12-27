package com.nexoai.ontology.adapters.in.rest;

import org.springframework.security.access.prepost.PreAuthorize;
import com.nexoai.ontology.adapters.in.rest.dto.CreatePropertyTypeRequest;
import com.nexoai.ontology.adapters.in.rest.dto.ObjectTypeResponse.PropertyTypeResponse;
import com.nexoai.ontology.core.domain.PropertyType;
import com.nexoai.ontology.core.domain.ports.in.ManagePropertyTypeUseCase;
import com.nexoai.ontology.core.schema.LifecycleService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ontology/object-types/{objectTypeId}/properties")
@RequiredArgsConstructor
public class PropertyTypeController {

    private final ManagePropertyTypeUseCase managePropertyUseCase;
    private final LifecycleService lifecycles;

    @PostMapping
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<PropertyTypeResponse> addProperty(
            @PathVariable UUID objectTypeId,
            @Valid @RequestBody CreatePropertyTypeRequest request) {

        PropertyType created = managePropertyUseCase.addProperty(objectTypeId, request.toCommand());
        return ResponseEntity.status(HttpStatus.CREATED).body(PropertyTypeResponse.from(created));
    }

    @DeleteMapping("/{propertyId}")
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<Void> removeProperty(
            @PathVariable UUID objectTypeId,
            @PathVariable UUID propertyId) {
        lifecycles.requireUnused(objectTypeId, propertyId);
        managePropertyUseCase.removeProperty(objectTypeId, propertyId);
        return ResponseEntity.noContent().build();
    }
}
