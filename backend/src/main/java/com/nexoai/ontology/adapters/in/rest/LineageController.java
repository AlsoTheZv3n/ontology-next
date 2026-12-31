package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.lineage.LineageService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/lineage")
@RequiredArgsConstructor
public class LineageController {

    private final LineageService lineage;

    @GetMapping("/{objectId}")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<LineageService.Entry> object(@PathVariable UUID objectId) {
        return lineage.of(objectId, null);
    }

    @GetMapping("/{objectId}/{propertyName}")
    @PreAuthorize("hasAuthority('objects:read')")
    public List<LineageService.Entry> property(@PathVariable UUID objectId, @PathVariable String propertyName) {
        return lineage.of(objectId, propertyName);
    }
}
