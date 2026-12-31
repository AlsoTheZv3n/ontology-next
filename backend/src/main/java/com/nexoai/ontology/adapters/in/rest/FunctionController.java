package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.functions.ComputedProperties;
import com.nexoai.ontology.core.functions.ComputedProperties.Computed;
import com.nexoai.ontology.core.functions.FunctionLog;
import com.nexoai.ontology.core.functions.FunctionService;
import com.nexoai.ontology.core.functions.FunctionService.Function;
import com.nexoai.ontology.core.functions.FunctionService.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

/** Functions and computed properties, see docs/functions.md. */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class FunctionController {

    public record FunctionRequest(@Size(max = 2000) String description, List<String> parameters, @NotBlank String expression) {}

    /** @param input fields that the formula reads */
    public record EvaluateRequest(@NotBlank String expression, JsonNode input) {}

    /** @param formula null to let the property be written again */
    public record FormulaRequest(String formula) {}

    private final FunctionService functions;
    private final ComputedProperties properties;
    private final FunctionLog log;

    @GetMapping("/functions")
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Function> list() {
        return functions.all();
    }

    @PutMapping("/functions/{name}")
    @PreAuthorize("hasAuthority('schema:write')")
    public Function save(@PathVariable String name, @Valid @RequestBody FunctionRequest r) {
        return functions.save(name, r.description(), r.parameters(), r.expression());
    }

    @DeleteMapping("/functions/{name}")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String name) {
        functions.delete(name);
    }

    /** Tries out a formula without saving it. */
    @PostMapping("/functions/evaluate")
    @PreAuthorize("hasAuthority('schema:write')")
    public Result evaluate(@Valid @RequestBody EvaluateRequest r) {
        return functions.evaluate(r.expression(), r.input());
    }

    /** What was executed, how long it took and whether it worked. The newest first. */
    @GetMapping("/functions/executions")
    @PreAuthorize("hasAuthority('schema:read')")
    public List<FunctionLog.Entry> executions(@RequestParam(required = false) String formula, @RequestParam(defaultValue = "100") int limit) {
        return log.read(formula, limit);
    }

    @GetMapping("/computed-properties")
    @PreAuthorize("hasAuthority('schema:read')")
    public List<Computed> computed() {
        return properties.all();
    }

    /** Objects that exist are calculated in the background. */
    @PutMapping("/ontology/object-types/{objectTypeId}/properties/{propertyId}/formula")
    @PreAuthorize("hasAuthority('schema:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setFormula(@PathVariable UUID objectTypeId, @PathVariable UUID propertyId, @RequestBody FormulaRequest r) {
        properties.set(objectTypeId, propertyId, r.formula() == null || r.formula().isBlank() ? null : r.formula().trim());
    }
}
