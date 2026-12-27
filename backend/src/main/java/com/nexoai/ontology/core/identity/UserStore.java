package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.security.TenantBoundSecret;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Users and one-time tokens of the current tenant. */
@Repository
@RequiredArgsConstructor
class UserStore {

    static final RowMapper<UserAccount> USER = (rs, i) -> new UserAccount(rs.getObject("id", UUID.class),
            rs.getString("email"), Role.valueOf(rs.getString("role")), rs.getBoolean("is_active"),
            rs.getObject("created_at", OffsetDateTime.class), rs.getObject("last_login_at", OffsetDateTime.class));

    enum Purpose {
        INVITATION("nxi_"), PASSWORD_RESET("nxr_");

        final String prefix;

        Purpose(String prefix) {
            this.prefix = prefix;
        }
    }

    record OneTimeToken(UUID id, String email, Role role) {}

    record Invitation(UUID id, String email, Role role, String createdBy, OffsetDateTime expiresAt) {}

    private final JdbcTemplate jdbc;

    Optional<UserAccount> byEmail(String email) {
        return jdbc.query("SELECT * FROM tenant_users WHERE email = ?", USER, email).stream().findFirst();
    }

    UserAccount byId(UUID id) {
        return jdbc.query("SELECT * FROM tenant_users WHERE id = ?", USER, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("User", id));
    }

    List<UserAccount> all() {
        return jdbc.query("SELECT * FROM tenant_users ORDER BY email", USER);
    }

    Optional<String> passwordHash(UUID id) {
        return jdbc.queryForList("SELECT password_hash FROM tenant_users WHERE id = ?", String.class, id)
                .stream().findFirst();
    }

    UserAccount create(String email, String passwordHash, Role role) {
        UUID id = jdbc.queryForObject(
                "INSERT INTO tenant_users (tenant_id, email, password_hash, role) VALUES (?, ?, ?, ?) RETURNING id",
                UUID.class, TenantContext.getTenantId(), email, passwordHash, role.name());
        return byId(id);
    }

    void updateRole(UUID id, Role role) {
        jdbc.update("UPDATE tenant_users SET role = ?, updated_at = now() WHERE id = ?", role.name(), id);
    }

    void updateActive(UUID id, boolean active) {
        jdbc.update("UPDATE tenant_users SET is_active = ?, updated_at = now() WHERE id = ?", active, id);
    }

    void updatePassword(UUID id, String passwordHash) {
        jdbc.update("UPDATE tenant_users SET password_hash = ?, updated_at = now() WHERE id = ?", passwordHash, id);
    }

    void touchLogin(UUID id) {
        jdbc.update("UPDATE tenant_users SET last_login_at = now() WHERE id = ?", id);
    }

    /** Locks the owners, so that two concurrent changes cannot remove the last two. */
    long activeOwnersForUpdate() {
        return jdbc.queryForList(
                "SELECT id FROM tenant_users WHERE role = 'OWNER' AND is_active FOR UPDATE", UUID.class).size();
    }

    String issue(Purpose purpose, String email, Role role, OffsetDateTime expiresAt) {
        // A newer token replaces the older ones for the same person
        jdbc.update("UPDATE user_tokens SET used_at = now() WHERE purpose = ? AND email = ? AND used_at IS NULL",
                purpose.name(), email);
        TenantBoundSecret secret = TenantBoundSecret.create(purpose.prefix, TenantContext.getTenantId());
        jdbc.update("INSERT INTO user_tokens (purpose, email, role, token_hash, created_by, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", purpose.name(), email, role == null ? null : role.name(),
                secret.hash(), TenantContext.getCurrentUser(), expiresAt);
        return secret.value();
    }

    /** Consumes a one-time token. Of two concurrent calls only one gets it. */
    Optional<OneTimeToken> redeem(Purpose purpose, TenantBoundSecret secret) {
        return jdbc.query("""
                UPDATE user_tokens SET used_at = now()
                 WHERE purpose = ? AND token_hash = ? AND used_at IS NULL AND expires_at > now()
                RETURNING id, email, role
                """, (rs, i) -> new OneTimeToken(rs.getObject("id", UUID.class), rs.getString("email"),
                rs.getString("role") == null ? null : Role.valueOf(rs.getString("role"))),
                purpose.name(), secret.hash()).stream().findFirst();
    }

    List<Invitation> openInvitations() {
        return jdbc.query("""
                SELECT * FROM user_tokens
                 WHERE purpose = 'INVITATION' AND used_at IS NULL AND expires_at > now() ORDER BY created_at
                """, (rs, i) -> new Invitation(rs.getObject("id", UUID.class), rs.getString("email"),
                Role.valueOf(rs.getString("role")), rs.getString("created_by"),
                rs.getObject("expires_at", OffsetDateTime.class)));
    }

    boolean withdrawInvitation(UUID id) {
        return jdbc.update("UPDATE user_tokens SET used_at = now() "
                + "WHERE id = ? AND purpose = 'INVITATION' AND used_at IS NULL", id) > 0;
    }

    /** Sessions go with the account; invitations and resets for the address are removed as well. */
    void delete(UUID id) {
        jdbc.update("DELETE FROM user_tokens WHERE email = (SELECT email FROM tenant_users WHERE id = ?)", id);
        jdbc.update("DELETE FROM tenant_users WHERE id = ?", id);
    }
}
