package com.nexoai.ontology.adapters.in.rest;

import com.nexoai.ontology.core.billing.UsageMeteringService;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class BillingController {

    private final UsageMeteringService usage;

    @GetMapping("/api/v1/billing/usage")
    @PreAuthorize("hasAuthority('reports:read')")
    public UsageMeteringService.Usage usage() {
        return usage.thisMonth(TenantContext.getTenantId());
    }
}
