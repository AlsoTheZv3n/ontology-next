package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.security.SecurityProperties;
import com.nexoai.ontology.core.security.TokenService;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Operators of the installation. They create and suspend workspaces and set plans. Their accounts
 * live outside all tenants, so no registration and no role change inside a tenant leads here.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PlatformService {

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final TokenService tokens;
    private final LoginAttempts attempts;
    private final TenantService tenants;
    private final UserService users;
    private final SecurityProperties properties;

    public record PlatformSession(String accessToken, long expiresInSeconds, String email) {}

    public record NewWorkspace(TenantService.Tenant tenant, UserService.IssuedToken ownerInvitation) {}

    private record Account(UUID id, String email, String passwordHash) {}

    public PlatformSession login(String email, String password, String address) {
        String login = AuthService.normalize(email);
        attempts.count("platform/" + login, address);
        List<Account> found = jdbc.query("SELECT * FROM platform_users WHERE email = ? AND is_active",
                (rs, i) -> new Account(rs.getObject("id", UUID.class), rs.getString("email"),
                        rs.getString("password_hash")), login);
        if (found.isEmpty() || !passwords.matches(password, found.getFirst().passwordHash())) {
            throw new OntologyException(ErrorCode.UNAUTHENTICATED, "E-mail address or password is wrong");
        }
        attempts.reset("platform/" + login);
        Account account = found.getFirst();
        return new PlatformSession(tokens.platformToken(account.id(), account.email()),
                tokens.accessTokenLifetime().toSeconds(), account.email());
    }

    /** A workspace with an invitation for its first owner. */
    public NewWorkspace createWorkspace(String slug, String name, String plan, String ownerEmail) {
        TenantService.Tenant tenant = tenants.create(slug, name, plan);
        return new NewWorkspace(tenant, TenantContext.callAs(tenant.id(), "platform",
                () -> users.inviteFirstOwner(ownerEmail)));
    }

    /** Creates the first administrator from the configuration. Later changes there have no effect. */
    @EventListener(ApplicationReadyEvent.class)
    public void createFirstAdministrator() {
        var admin = properties.platformAdmin();
        if (admin.email().isBlank() || admin.password().isBlank()) return;
        String email = AuthService.normalize(admin.email());
        PasswordPolicy.check(admin.password(), email);
        int created = jdbc.update("""
                INSERT INTO platform_users (email, password_hash)
                SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM platform_users)
                ON CONFLICT DO NOTHING
                """, email, passwords.encode(admin.password()));
        if (created > 0) log.info("Created the first platform administrator");
    }
}
