package com.nexoai.ontology.adapters.in.rest;

import org.springframework.security.access.prepost.PreAuthorize;
import com.nexoai.ontology.adapters.in.rest.dto.CreateLinkTypeRequest;
import com.nexoai.ontology.adapters.in.rest.dto.CreatePropertyTypeRequest;
import com.nexoai.ontology.adapters.in.rest.dto.LinkTypeResponse;
import com.nexoai.ontology.core.domain.LinkType;
import com.nexoai.ontology.core.domain.ports.in.ManageLinkTypeUseCase;
import com.nexoai.ontology.core.domain.ports.in.ManageLinkTypeUseCase.CreateLinkTypeCommand;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/ontology/link-types")
@RequiredArgsConstructor
public class LinkTypeController {

    private final ManageLinkTypeUseCase manageLinkUseCase;

    @PostMapping
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<LinkTypeResponse> create(@Valid @RequestBody CreateLinkTypeRequest request) {
        CreateLinkTypeCommand command = new CreateLinkTypeCommand(
                request.apiName(), request.displayName(),
                request.sourceObjectTypeId(), request.targetObjectTypeId(),
                request.cardinality(), request.description(),
                request.properties() == null ? null : request.properties().stream().map(CreatePropertyTypeRequest::toCommand).toList());

        LinkType created = manageLinkUseCase.createLinkType(command);
        return ResponseEntity.status(HttpStatus.CREATED).body(LinkTypeResponse.from(created));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public ResponseEntity<List<LinkTypeResponse>> getAll() {
        List<LinkTypeResponse> response = manageLinkUseCase.getAllLinkTypes().stream()
                .map(LinkTypeResponse::from)
                .toList();
        return ResponseEntity.ok(response);
    }

    @PostMapping("/{id}/properties")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.CREATED)
    public LinkTypeResponse addProperty(@PathVariable UUID id, @Valid @RequestBody CreatePropertyTypeRequest request) {
        return LinkTypeResponse.from(manageLinkUseCase.addLinkProperty(id, request.toCommand()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('schema:write')")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        manageLinkUseCase.deleteLinkType(id);
        return ResponseEntity.noContent().build();
    }
}
