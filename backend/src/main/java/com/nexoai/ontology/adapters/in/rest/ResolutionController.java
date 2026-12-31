package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.access.ObjectReader;
import com.nexoai.ontology.core.entityresolution.ResolutionService;
import com.nexoai.ontology.core.entityresolution.ResolutionService.Decision;
import com.nexoai.ontology.core.entityresolution.ResolutionService.Pair;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Review of possible duplicates. */
@RestController
@RequestMapping("/api/v1/resolution")
@RequiredArgsConstructor
public class ResolutionController {

    private final ResolutionService resolution;
    private final ObjectReader reader;

    @GetMapping("/pending")
    @PreAuthorize("hasAuthority('quality:read')")
    public List<Pair> pending(@RequestParam(defaultValue = "50") int limit) {
        return reader.duplicates(limit);
    }

    @PostMapping("/scan")
    @PreAuthorize("hasAuthority('quality:manage')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Integer> scan(@RequestParam String objectType) {
        return Map.of("objects", resolution.scan(objectType));
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('quality:manage')")
    public Decision approve(@PathVariable UUID id, @RequestParam(required = false) UUID winner) {
        return resolution.approve(id, winner);
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('quality:manage')")
    public Decision reject(@PathVariable UUID id) {
        return resolution.reject(id);
    }

    @PostMapping("/{id}/undo")
    @PreAuthorize("hasAuthority('quality:manage')")
    public Decision undo(@PathVariable UUID id) {
        return resolution.undo(id);
    }
}
