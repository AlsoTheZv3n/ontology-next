package com.nexoai.ontology.adapters.in.rest;

import org.springframework.security.access.prepost.PreAuthorize;
import com.nexoai.ontology.adapters.in.rest.dto.*;
import com.nexoai.ontology.core.domain.ObjectType;
import com.nexoai.ontology.core.domain.ports.in.*;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.PropertyTypeCommand;
import com.nexoai.ontology.core.domain.ports.in.RegisterObjectTypeUseCase.RegisterObjectTypeCommand;
import com.nexoai.ontology.core.domain.ports.in.UpdateObjectTypeUseCase.UpdateObjectTypeCommand;
import com.nexoai.ontology.core.schema.MatchRuleService;
import com.nexoai.ontology.core.schema.MatchRules;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ontology/object-types")
@RequiredArgsConstructor
public class ObjectTypeController {

    private final RegisterObjectTypeUseCase registerUseCase;
    private final UpdateObjectTypeUseCase updateUseCase;
    private final QueryObjectTypeUseCase queryUseCase;
    private final SchemaCatalog catalog;
    private final MatchRuleService matchRules;

    @PostMapping
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<ObjectTypeResponse> create(@Valid @RequestBody CreateObjectTypeRequest request) {
        List<PropertyTypeCommand> props = request.properties() != null
                ? request.properties().stream()
                    .map(CreatePropertyTypeRequest::toCommand)
                    .toList()
                : List.of();

        RegisterObjectTypeCommand command = new RegisterObjectTypeCommand(
                request.apiName(), request.displayName(), request.description(),
                request.icon(), request.color(), request.unknownProperties(), props);

        ObjectType created = registerUseCase.registerObjectType(command);
        return ResponseEntity.status(HttpStatus.CREATED).body(ObjectTypeResponse.from(created));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public ResponseEntity<List<ObjectTypeResponse>> getAll() {
        List<ObjectTypeResponse> response = queryUseCase.getAllObjectTypes().stream()
                .map(ObjectTypeResponse::from)
                .toList();
        return ResponseEntity.ok(response);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('schema:read')")
    public ResponseEntity<ObjectTypeResponse> getById(@PathVariable UUID id) {
        ObjectType objectType = queryUseCase.getObjectType(id);
        return ResponseEntity.ok(ObjectTypeResponse.from(objectType));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<ObjectTypeResponse> update(@PathVariable UUID id,
                                                      @Valid @RequestBody UpdateObjectTypeRequest request) {
        UpdateObjectTypeCommand command = new UpdateObjectTypeCommand(
                request.displayName(), request.description(), request.icon(), request.color());
        ObjectType updated = updateUseCase.updateObjectType(id, command);
        return ResponseEntity.ok(ObjectTypeResponse.from(updated));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<Void> deactivate(@PathVariable UUID id) {
        updateUseCase.deactivateObjectType(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/match-rules")
    @PreAuthorize("hasAuthority('schema:read')")
    public ResponseEntity<MatchRules> matchRules(@PathVariable UUID id) {
        MatchRules rules = catalog.type(id).matchRules();
        return rules == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(rules);
    }

    /** How duplicates are recognised, see docs/duplicates.md. The objects that exist are checked in the background. */
    @PutMapping("/{id}/match-rules")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void setMatchRules(@PathVariable UUID id, @RequestBody MatchRules rules) {
        matchRules.set(id, rules);
    }

    @DeleteMapping("/{id}/match-rules")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void removeMatchRules(@PathVariable UUID id) {
        matchRules.set(id, null);
    }
}
