package com.nexoai.ontology.adapters.in.rest.auth;

import com.nexoai.ontology.core.identity.TenantService;
import com.nexoai.ontology.core.identity.UserAccount;
import com.nexoai.ontology.core.identity.UserService;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Users, invitations and the workspace of the caller. */
@RestController
@RequiredArgsConstructor
public class UserController {

    private static final String MANAGE_USERS = "hasAuthority('users:manage')";

    private final UserService users;
    private final TenantService tenants;

    public record InviteRequest(@NotBlank @Email @Size(max = 255) String email, @NotNull Role role) {}

    /** Fields that are absent stay as they are. */
    public record UpdateUser(Role role, Boolean active) {}

    public record Workspace(TenantService.Tenant tenant, TenantService.Usage usage) {}

    @GetMapping("/api/v1/users")
    @PreAuthorize(MANAGE_USERS)
    public List<UserAccount> list() {
        return users.list();
    }

    @PatchMapping("/api/v1/users/{id}")
    @PreAuthorize(MANAGE_USERS)
    public UserAccount update(@PathVariable UUID id, @RequestBody UpdateUser body) {
        UserAccount user = users.get(id);
        if (body.role() != null) user = users.changeRole(id, body.role());
        if (body.active() != null) user = users.setActive(id, body.active());
        return user;
    }

    @PostMapping("/api/v1/users/{id}/password-reset")
    @PreAuthorize(MANAGE_USERS)
    @ResponseStatus(HttpStatus.CREATED)
    public UserService.IssuedToken startPasswordReset(@PathVariable UUID id) {
        return users.startPasswordReset(id);
    }

    @GetMapping("/api/v1/invitations")
    @PreAuthorize(MANAGE_USERS)
    public List<UserService.OpenInvitation> invitations() {
        return users.invitations();
    }

    @PostMapping("/api/v1/invitations")
    @PreAuthorize(MANAGE_USERS)
    @ResponseStatus(HttpStatus.CREATED)
    public UserService.IssuedToken invite(@Valid @RequestBody InviteRequest body) {
        return users.invite(body.email(), body.role());
    }

    @DeleteMapping("/api/v1/invitations/{id}")
    @PreAuthorize(MANAGE_USERS)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void withdraw(@PathVariable UUID id) {
        users.withdrawInvitation(id);
    }

    /** Own workspace with plan limits and current usage. */
    @GetMapping("/api/v1/tenant")
    @PreAuthorize("hasAuthority('schema:read')")
    public Workspace tenant() {
        UUID id = TenantContext.getTenantId();
        return new Workspace(tenants.byId(id), tenants.usage(id));
    }
}
