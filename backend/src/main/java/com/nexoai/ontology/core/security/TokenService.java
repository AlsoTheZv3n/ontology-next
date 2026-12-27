package com.nexoai.ontology.core.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * Signed, short-lived tokens. The audience separates their uses: a WebSocket ticket is no access
 * token, and a platform token opens no tenant endpoint.
 */
@Service
@DependsOn("secretsGuard")
public class TokenService {

    public enum Audience {
        API("nexo-api"), PLATFORM("nexo-platform"), WEBSOCKET("nexo-ws");

        private final String value;

        Audience(String value) {
            this.value = value;
        }
    }

    /** Verified content of a token. {@code tenantId} and {@code role} are null for platform tokens. */
    public record Verified(Audience audience, UUID userId, String name, UUID tenantId, Role role) {}

    private static final Duration TICKET_LIFETIME = Duration.ofSeconds(30);

    private final SecretKey key;
    private final SecurityProperties.Jwt settings;
    private final Clock clock = Clock.systemUTC();

    public TokenService(SecurityProperties properties) {
        this.settings = properties.jwt();
        this.key = Keys.hmacShaKeyFor(settings.secret().getBytes(StandardCharsets.UTF_8));
    }

    public String accessToken(UUID userId, String email, UUID tenantId, Role role) {
        return sign(Audience.API, userId, email, tenantId, role, settings.accessTokenLifetime());
    }

    public String platformToken(UUID userId, String email) {
        return sign(Audience.PLATFORM, userId, email, null, null, settings.accessTokenLifetime());
    }

    /** Lets a browser authenticate a WebSocket handshake, where it cannot set headers. */
    public String webSocketTicket(UUID userId, String email, UUID tenantId) {
        return sign(Audience.WEBSOCKET, userId, email, tenantId, null, TICKET_LIFETIME);
    }

    public Duration accessTokenLifetime() {
        return settings.accessTokenLifetime();
    }

    private String sign(Audience audience, UUID userId, String name, UUID tenantId, Role role, Duration lifetime) {
        Instant now = clock.instant();
        var builder = Jwts.builder()
                .id(UUID.randomUUID().toString())
                .issuer(settings.issuer())
                .audience().add(audience.value).and()
                .subject(userId.toString())
                .claim("name", name)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(lifetime)));
        if (tenantId != null) builder.claim("tenant", tenantId.toString());
        if (role != null) builder.claim("role", role.name());
        return builder.signWith(key).compact();
    }

    /** @throws JwtException when signature, issuer, audience or expiry do not match */
    public Verified verify(String token, Audience audience) {
        Claims claims = Jwts.parser()
                .verifyWith(key)
                .requireIssuer(settings.issuer())
                .requireAudience(audience.value)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        try {
            String tenant = claims.get("tenant", String.class);
            String role = claims.get("role", String.class);
            return new Verified(audience, UUID.fromString(claims.getSubject()), claims.get("name", String.class),
                    tenant == null ? null : UUID.fromString(tenant), role == null ? null : Role.valueOf(role));
        } catch (IllegalArgumentException e) {
            throw new JwtException("Malformed claims", e);
        }
    }
}
