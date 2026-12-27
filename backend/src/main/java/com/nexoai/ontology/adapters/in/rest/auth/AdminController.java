package com.nexoai.ontology.adapters.in.rest.auth;

import com.nexoai.ontology.core.billing.UsageMeteringService;
import com.nexoai.ontology.core.identity.PlatformService;
import com.nexoai.ontology.core.identity.TenantService;
import com.nexoai.ontology.core.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Operation of the installation. Requires a platform token, which no tenant user can obtain. */
@RestController
@RequiredArgsConstructor
public class AdminController {

    private static final String PLATFORM = "hasAuthority('platform:admin')";

    private final PlatformService platform;
    private final TenantService tenants;
    private final UsageMeteringService metering;

    public record PlatformLogin(@NotBlank String email, @NotBlank String password) {}

    public record CreateWorkspace(@NotBlank String slug, @NotBlank String name, @NotBlank String plan,
                                  @NotBlank @Email String ownerEmail) {}

    public record ChangePlan(@NotBlank String plan) {}

    public record ChangeStatus(@NotNull Boolean active) {}

    @PostMapping("/api/platform/auth/login")
    @PreAuthorize("permitAll()")
    public PlatformService.PlatformSession login(@Valid @RequestBody PlatformLogin body, HttpServletRequest request) {
        return platform.login(body.email(), body.password(), request.getRemoteAddr());
    }

    @GetMapping("/api/admin/tenants")
    @PreAuthorize(PLATFORM)
    public List<TenantService.Tenant> list() {
        return tenants.all();
    }

    @PostMapping("/api/admin/tenants")
    @PreAuthorize(PLATFORM)
    @ResponseStatus(HttpStatus.CREATED)
    public PlatformService.NewWorkspace create(@Valid @RequestBody CreateWorkspace body) {
        return platform.createWorkspace(body.slug(), body.name(), body.plan(), body.ownerEmail());
    }

    @GetMapping("/api/admin/tenants/{id}/usage")
    @PreAuthorize(PLATFORM)
    public Map<String, Object> usage(@PathVariable UUID id) {
        TenantService.Tenant tenant = tenants.byId(id);
        return Map.of("tenant", tenant, "current", tenants.usage(id),
                "events", TenantContext.callAs(id, "system:usage", () -> metering.getUsageSummary(id)));
    }

    @PutMapping("/api/admin/tenants/{id}/plan")
    @PreAuthorize(PLATFORM)
    public TenantService.Tenant changePlan(@PathVariable UUID id, @Valid @RequestBody ChangePlan body) {
        tenants.byId(id);
        return tenants.changePlan(id, body.plan());
    }

    @PutMapping("/api/admin/tenants/{id}/status")
    @PreAuthorize(PLATFORM)
    public TenantService.Tenant changeStatus(@PathVariable UUID id, @Valid @RequestBody ChangeStatus body) {
        tenants.byId(id);
        return tenants.setActive(id, body.active());
    }
}
