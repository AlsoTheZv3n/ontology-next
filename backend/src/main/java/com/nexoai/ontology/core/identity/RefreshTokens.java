package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.security.SecurityProperties;
import com.nexoai.ontology.core.security.TenantBoundSecret;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Refresh tokens with rotation: each one works once and is replaced by the next of its family.
 * If a used token shows up again, it was copied, and the whole family is revoked.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class RefreshTokens {

    static final String PREFIX = "nxs_";

    private final JdbcTemplate jdbc;
    private final SecurityProperties properties;

    record Session(UUID userId, UUID familyId) {}

    String start(UUID userId) {
        return issue(userId, UUID.randomUUID());
    }

    String next(Session session) {
        return issue(session.userId(), session.familyId());
    }

    private String issue(UUID userId, UUID familyId) {
        TenantBoundSecret secret = TenantBoundSecret.create(PREFIX, TenantContext.getTenantId());
        jdbc.update("INSERT INTO refresh_tokens (user_id, family_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
                userId, familyId, secret.hash(),
                OffsetDateTime.now().plus(properties.jwt().refreshTokenLifetime()));
        return secret.value();
    }

    Optional<Session> redeem(TenantBoundSecret secret) {
        List<Session> valid = jdbc.query("""
                UPDATE refresh_tokens SET used_at = now()
                 WHERE token_hash = ? AND used_at IS NULL AND revoked_at IS NULL AND expires_at > now()
                RETURNING user_id, family_id
                """, (rs, i) -> new Session(rs.getObject("user_id", UUID.class),
                rs.getObject("family_id", UUID.class)), secret.hash());
        if (!valid.isEmpty()) return Optional.of(valid.getFirst());

        List<Map<String, Object>> reused = jdbc.queryForList(
                "SELECT family_id FROM refresh_tokens WHERE token_hash = ? AND used_at IS NOT NULL AND revoked_at IS NULL",
                secret.hash());
        for (Map<String, Object> row : reused) {
            log.warn("Refresh token was used twice; revoking session {}", row.get("family_id"));
            jdbc.update("UPDATE refresh_tokens SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL",
                    row.get("family_id"));
        }
        return Optional.empty();
    }

    void revoke(TenantBoundSecret secret) {
        jdbc.update("""
                UPDATE refresh_tokens SET revoked_at = now()
                 WHERE revoked_at IS NULL
                   AND family_id IN (SELECT family_id FROM refresh_tokens WHERE token_hash = ?)
                """, secret.hash());
    }

    void revokeAll(UUID userId) {
        jdbc.update("UPDATE refresh_tokens SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL", userId);
    }
}
