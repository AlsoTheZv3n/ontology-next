package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.quality.DataQualityService;
import com.nexoai.ontology.core.quality.DataQualityService.Report;
import com.nexoai.ontology.core.quality.DataQualityService.Rule;
import com.nexoai.ontology.core.quality.DataQualityService.RuleType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/quality/{objectType}")
@RequiredArgsConstructor
public class DataQualityController {

    public record RuleRequest(@NotBlank String propertyName, @NotNull RuleType ruleType, @Size(max = 500) String value,
                              @NotBlank @Size(max = 500) String errorMessage) {}

    private final DataQualityService quality;

    @GetMapping("/report")
    @PreAuthorize("hasAuthority('quality:read')")
    public Report latest(@PathVariable String objectType) {
        return quality.latest(objectType).orElseThrow(() -> OntologyException.notFound("Report for", objectType));
    }

    @PostMapping("/scan")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @PreAuthorize("hasAuthority('quality:manage')")
    public Report scan(@PathVariable String objectType) {
        return quality.scan(objectType);
    }

    @GetMapping("/rules")
    @PreAuthorize("hasAuthority('quality:read')")
    public List<Rule> rules(@PathVariable String objectType) {
        return quality.rules(objectType);
    }

    @PostMapping("/rules")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('quality:manage')")
    public Rule addRule(@PathVariable String objectType, @Valid @RequestBody RuleRequest r) {
        return quality.addRule(objectType, r.propertyName(), r.ruleType(), r.value(), r.errorMessage());
    }

    @DeleteMapping("/rules/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasAuthority('quality:manage')")
    public void deleteRule(@PathVariable String objectType, @PathVariable UUID id) {
        quality.deleteRule(objectType, id);
    }
}
