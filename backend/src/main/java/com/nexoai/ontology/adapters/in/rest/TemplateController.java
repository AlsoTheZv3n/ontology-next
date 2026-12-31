package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.template.Template;
import com.nexoai.ontology.core.template.TemplateService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Ready-made object types and link types. */
@RestController
@RequestMapping("/api/v1/templates")
@RequiredArgsConstructor
public class TemplateController {

    private final TemplateService templates;

    @GetMapping
    @PreAuthorize("hasAuthority('schema:read')")
    public List<TemplateService.Overview> list() {
        return templates.all();
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('schema:read')")
    public Template get(@PathVariable String id) {
        return templates.get(id);
    }

    @PostMapping("/{id}/install")
    @PreAuthorize("hasAuthority('schema:write')")
    public TemplateService.Installation install(@PathVariable String id) {
        return templates.install(id);
    }
}
