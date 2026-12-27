package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.connector.ConnectorCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/connector-catalog")
@RequiredArgsConstructor
public class ConnectorCatalogController {

    private final ConnectorCatalog catalog;

    @GetMapping
    @PreAuthorize("hasAuthority('connectors:read')")
    public List<ConnectorCatalog.Entry> list() {
        return catalog.all();
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('connectors:read')")
    public ConnectorCatalog.Entry get(@PathVariable String id) {
        return catalog.get(id);
    }
}
