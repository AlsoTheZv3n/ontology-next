package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.identity.TenantService.Tenant;
import com.nexoai.ontology.core.identity.UserStore.Purpose;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.security.SecurityProperties;
import com.nexoai.ontology.core.security.TenantBoundSecret;
import com.nexoai.ontology.core.security.TokenService;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Login, session renewal, registration, and redeeming invitations and password resets. */
@Service
public class AuthService {

    /** Access token for the response body, refresh token for the cookie. */
    public record Session(String accessToken, long expiresInSeconds, String refreshToken,
                          UserAccount user, Tenant tenant) {}

    private final TenantService tenants;
    private final UserStore users;
    private final RefreshTokens refreshTokens;
    private final TokenService tokens;
    private final PasswordEncoder passwords;
    private final LoginAttempts attempts;
    private final SecurityProperties properties;
    private final AuditEventService audit;
    private final TransactionTemplate transaction;
    /** Compared when there is no such user, so that the response time does not tell. */
    private final String decoyHash;

    public AuthService(TenantService tenants, UserStore users, RefreshTokens refreshTokens, TokenService tokens,
                       PasswordEncoder passwords, LoginAttempts attempts, SecurityProperties properties,
                       AuditEventService audit, PlatformTransactionManager transactionManager) {
        this.tenants = tenants;
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.tokens = tokens;
        this.passwords = passwords;
        this.attempts = attempts;
        this.properties = properties;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactionManager);
        this.decoyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public Session login(String slug, String email, String password, String address) {
        String workspace = slug.trim().toLowerCase(Locale.ROOT);
        String login = normalize(email);
        String account = workspace + "/" + login;
        attempts.count(account, address);

        Optional<Tenant> tenant = tenants.activeBySlug(workspace);
        Optional<Session> session = tenant.flatMap(t -> inTenant(t.id(), login, () -> {
            Optional<UserAccount> user = users.byEmail(login);
            String hash = user.flatMap(u -> users.passwordHash(u.id())).orElse(decoyHash);
            boolean matches = passwords.matches(password, hash);
            if (user.isEmpty() || !matches || !user.get().active()) {
                audit.record("SECURITY", "LOGIN_FAILED", "user", user.map(UserAccount::id).orElse(null), Map.of());
                return Optional.<Session>empty();
            }
            users.touchLogin(user.get().id());
            audit.record("SECURITY", "LOGIN", "user", user.get().id(), Map.of());
            return Optional.of(open(user.get(), t));
        }));
        if (tenant.isEmpty()) passwords.matches(password, decoyHash);
        if (session.isEmpty()) throw invalidCredentials();
        attempts.reset(account);
        return session.get();
    }

    /** Exchanges a refresh token. Role and status are read again, so changes take effect here. */
    public Session refresh(String refreshToken) {
        TenantBoundSecret secret = TenantBoundSecret.parse(RefreshTokens.PREFIX, refreshToken)
                .orElseThrow(AuthService::sessionExpired);
        // The transaction commits before the failure is reported: a detected reuse stays revoked
        Optional<Session> session = inTenant(secret.tenantId(), "system:refresh", () ->
                refreshTokens.redeem(secret).flatMap(s -> {
                    UserAccount user = users.byId(s.userId());
                    Tenant tenant = tenants.byId(secret.tenantId());
                    if (!user.active() || !tenant.active()) return Optional.empty();
                    return Optional.of(session(user, tenant, refreshTokens.next(s)));
                }));
        return session.orElseThrow(AuthService::sessionExpired);
    }

    public void logout(String refreshToken) {
        TenantBoundSecret.parse(RefreshTokens.PREFIX, refreshToken).ifPresent(secret ->
                inTenant(secret.tenantId(), "system:logout", () -> {
                    refreshTokens.revoke(secret);
                    return null;
                }));
    }

    public boolean registrationEnabled() {
        return properties.registration().enabled();
    }

    /** Self-service: a new workspace with the caller as owner. */
    public Session register(String slug, String name, String email, String password) {
        if (!registrationEnabled()) {
            throw new OntologyException(ErrorCode.FORBIDDEN, "Registration is disabled. Ask for an invitation.");
        }
        String address = normalize(email);
        PasswordPolicy.check(password, address);
        String hash = passwords.encode(password);
        Tenant tenant = tenants.create(slug, name, "FREE");
        return inTenant(tenant.id(), address, () -> {
            UserAccount owner = users.create(address, hash, Role.OWNER);
            audit.record("SECURITY", "WORKSPACE_REGISTERED", "tenant", tenant.id(), Map.of());
            return open(owner, tenant);
        });
    }

    public Session acceptInvitation(String token, String password) {
        TenantBoundSecret secret = TenantBoundSecret.parse(Purpose.INVITATION.prefix, token)
                .orElseThrow(AuthService::invalidLink);
        return inTenant(secret.tenantId(), "system:invitation", () -> {
            var invitation = users.redeem(Purpose.INVITATION, secret).orElseThrow(AuthService::invalidLink);
            PasswordPolicy.check(password, invitation.email());
            if (users.byEmail(invitation.email()).isPresent()) {
                throw new OntologyException(ErrorCode.CONFLICT, "This user already exists");
            }
            UserAccount user = users.create(invitation.email(), passwords.encode(password), invitation.role());
            audit.record("SECURITY", "INVITATION_ACCEPTED", "user", user.id(), Map.of("role", user.role()));
            return open(user, tenants.byId(secret.tenantId()));
        });
    }

    public void resetPassword(String token, String password) {
        TenantBoundSecret secret = TenantBoundSecret.parse(Purpose.PASSWORD_RESET.prefix, token)
                .orElseThrow(AuthService::invalidLink);
        inTenant(secret.tenantId(), "system:password-reset", () -> {
            var reset = users.redeem(Purpose.PASSWORD_RESET, secret).orElseThrow(AuthService::invalidLink);
            PasswordPolicy.check(password, reset.email());
            UserAccount user = users.byEmail(reset.email()).orElseThrow(AuthService::invalidLink);
            users.updatePassword(user.id(), passwords.encode(password));
            refreshTokens.revokeAll(user.id());
            audit.record("SECURITY", "PASSWORD_RESET", "user", user.id(), Map.of());
            return null;
        });
    }

    private Session open(UserAccount user, Tenant tenant) {
        return session(user, tenant, refreshTokens.start(user.id()));
    }

    private Session session(UserAccount user, Tenant tenant, String refreshToken) {
        return new Session(tokens.accessToken(user.id(), user.email(), tenant.id(), user.role()),
                tokens.accessTokenLifetime().toSeconds(), refreshToken, user, tenant);
    }

    /** Enters the tenant first and opens the transaction second, so the connection is bound to it. */
    private <T> T inTenant(UUID tenantId, String actor, Supplier<T> work) {
        return TenantContext.callAs(tenantId, actor, () -> transaction.execute(status -> work.get()));
    }

    static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static OntologyException invalidCredentials() {
        return new OntologyException(ErrorCode.UNAUTHENTICATED, "Workspace, e-mail address or password is wrong");
    }

    private static OntologyException sessionExpired() {
        return new OntologyException(ErrorCode.UNAUTHENTICATED, "The session has expired. Log in again.");
    }

    private static OntologyException invalidLink() {
        return new OntologyException(ErrorCode.NOT_FOUND, "This link is invalid, expired or already used");
    }
}
