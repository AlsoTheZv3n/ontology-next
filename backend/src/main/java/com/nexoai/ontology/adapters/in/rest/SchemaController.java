package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.schema.SchemaBundle;
import com.nexoai.ontology.core.schema.SchemaBundleService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The whole schema as one document, for code generators and for taking it to another workspace. */
@RestController
@RequestMapping("/api/v1/ontology/schema")
@RequiredArgsConstructor
public class SchemaController {

    private final SchemaBundleService bundles;

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public SchemaBundle export() {
        return bundles.export();
    }

    /** Creates what is missing. Nothing that exists is changed. */
    @PostMapping
    @PreAuthorize("hasAuthority('schema:write')")
    public SchemaBundleService.Installation install(@RequestBody SchemaBundle schema) {
        return bundles.install(schema);
    }
}
