package com.nexoai.ontology.core.connector.oauth;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.connector.ConnectorException;
import com.nexoai.ontology.core.crypto.CryptoService;
import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.net.OutboundHttp;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Accounts at other services that a workspace connected (OAuth 2, authorization code with PKCE). Tokens are
 * encrypted, renewed before they expire, and only sent to the servers the operator allowed for the service.
 */
@Service
public class OAuthConnections implements SecretHolder {

    public enum Status {
        ACTIVE,
        /** The consent was withdrawn or ran out; a person has to connect the account again. */
        NEEDS_AUTHORIZATION
    }

    public record Connection(UUID id, String provider, String providerName, Status status, String scope, String createdBy, Instant createdAt,
                             Instant updatedAt) {}

    /** @param browserSecret the browser that starts has to present it at the end, so that nobody can finish a consent for someone else */
    public record Authorization(String url, String browserSecret) {}

    /** @param error null, or a short code: {@code denied}, {@code expired}, {@code failed} */
    public record Outcome(UUID connectionId, String error) {}

    private record Tokens(UUID id, String provider, Status status, String access, String refresh, Instant expiresAt) {
        /** Without the tokens. */
        @Override
        public String toString() {
            return "Tokens[" + id + "]";
        }
    }

    private record State(String provider, UUID connectionId, String browserHash, String verifier, String createdBy, Instant createdAt) {}

    public static final String CALLBACK = "/api/v1/oauth/callback";
    public static final Duration CONSENT_LIFETIME = Duration.ofMinutes(10);
    /** Clocks differ, and a request needs a moment to arrive. */
    private static final Duration MARGIN = Duration.ofMinutes(1);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final Set<String> CONSENT_GONE = Set.of("invalid_grant", "bad_refresh_token", "bad_verification_code", "expired_token");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final OAuthProviders providers;
    private final CryptoService crypto;
    private final OutboundHttp http;
    private final ObjectMapper mapper;
    private final NotificationService notifications;
    private final AuditEventService audit;
    private final Clock clock;
    private final TransactionTemplate separate;
    private final String callback;

    OAuthConnections(JdbcTemplate jdbc, OAuthProviders providers, CryptoService crypto, OutboundHttp http, ObjectMapper mapper,
                     NotificationService notifications, AuditEventService audit, Clock clock, PlatformTransactionManager transactions,
                     @Value("${nexo.public-url}") String publicUrl) {
        this.jdbc = jdbc;
        this.providers = providers;
        this.crypto = crypto;
        this.http = http;
        this.mapper = mapper;
        this.notifications = notifications;
        this.audit = audit;
        this.clock = clock;
        this.separate = new TransactionTemplate(transactions);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.callback = publicUrl.replaceAll("/+$", "") + CALLBACK;
    }

    @Transactional(readOnly = true)
    public List<Connection> all() {
        return jdbc.query("SELECT c.*, p.display_name FROM oauth_connections c JOIN connector_oauth_clients p ON p.connector_id = c.provider ORDER BY c.created_at",
                (rs, i) -> new Connection(rs.getObject("id", UUID.class), rs.getString("provider"), rs.getString("display_name"), Status.valueOf(rs.getString("status")),
                        rs.getString("scope"), rs.getString("created_by"), instant(rs, "created_at"), instant(rs, "updated_at")));
    }

    @Transactional
    public void delete(UUID id) {
        List<String> users = jdbc.queryForList("SELECT display_name FROM data_source_definitions WHERE config ->> 'oauthConnectionId' = ? ORDER BY 1", String.class, id.toString());
        if (!users.isEmpty()) throw new OntologyException(ErrorCode.CONFLICT, "Data sources use this connection: " + String.join(", ", users));
        if (jdbc.update("DELETE FROM oauth_connections WHERE id = ?", id) == 0) throw OntologyException.notFound("Connection", id);
        audit.record("CONFIG", "CONNECTION_DELETED", "oauth_connection", id, Map.of());
    }

    // Consent ----------------------------------------------------------------------------------------

    /** @param connectionId to renew the consent of a connection, or null for a new one */
    @Transactional
    public Authorization authorize(String provider, UUID connectionId) {
        if (!callback.startsWith("http")) throw new OntologyException(ErrorCode.CONFLICT, "The operator has not set the public address of the platform (PUBLIC_URL)");
        OAuthProvider p = providers.get(provider);
        if (connectionId != null && read(connectionId, "").filter(t -> t.provider().equals(provider)).isEmpty()) {
            throw OntologyException.notFound("Connection", connectionId);
        }
        String state = TenantContext.getTenantId() + "." + random(), browser = random(), verifier = random();
        jdbc.update("DELETE FROM oauth_states WHERE created_at < now() - interval '1 hour'");
        jdbc.update("INSERT INTO oauth_states (state_hash, provider, connection_id, browser_hash, code_verifier, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                sha256(state), provider, connectionId, sha256(browser), crypto.encrypt(verifier), TenantContext.getCurrentUser(), time(clock.instant()));
        Map<String, String> parameters = new LinkedHashMap<>(p.authParameters());
        parameters.put("response_type", "code");
        parameters.put("client_id", p.clientId());
        parameters.put("redirect_uri", callback);
        if (!p.scopes().isBlank()) parameters.put("scope", p.scopes());
        parameters.put("state", state);
        if (p.pkce()) {
            parameters.put("code_challenge", Base64.getUrlEncoder().withoutPadding().encodeToString(digest(verifier)));
            parameters.put("code_challenge_method", "S256");
        }
        return new Authorization(p.authUrl() + (p.authUrl().contains("?") ? "&" : "?") + OutboundHttp.form(parameters), browser);
    }

    /** The service sends the browser back. Nobody is logged in here; the state says which workspace it is. */
    public Outcome finish(String state, String code, String error, String browserSecret) {
        UUID tenant;
        try {
            tenant = UUID.fromString(state == null ? "" : state.split("\\.")[0]);
        } catch (IllegalArgumentException e) {
            return new Outcome(null, "expired");
        }
        return TenantContext.callAs(tenant, "system:oauth", () -> {
            Optional<State> found = separate.execute(s -> jdbc.query("DELETE FROM oauth_states WHERE state_hash = ? RETURNING *", (rs, i) ->
                    new State(rs.getString("provider"), rs.getObject("connection_id", UUID.class), rs.getString("browser_hash"),
                            crypto.decrypt(rs.getString("code_verifier")), rs.getString("created_by"), instant(rs, "created_at")), sha256(state)).stream().findFirst());
            if (found.isEmpty() || found.get().createdAt().plus(CONSENT_LIFETIME).isBefore(clock.instant())
                    || browserSecret == null || !sha256(browserSecret).equals(found.get().browserHash())) return new Outcome(null, "expired");
            if (error != null || code == null) return new Outcome(found.get().connectionId(), "denied");
            return TenantContext.callAs(tenant, found.get().createdBy(), () -> connect(found.get(), code));
        });
    }

    private Outcome connect(State state, String code) {
        OAuthProvider provider = providers.get(state.provider());
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", callback);
        if (provider.pkce()) form.put("code_verifier", state.verifier());
        Instant asked = clock.instant();
        Answer answer;
        try {
            answer = token(provider, form);
        } catch (ConnectorException e) {
            return new Outcome(state.connectionId(), "failed");
        }
        if (answer.error() != null) return new Outcome(state.connectionId(), "failed");
        return separate.execute(s -> {
            UUID id = state.connectionId() == null ? UUID.randomUUID() : state.connectionId();
            jdbc.update("""
                    INSERT INTO oauth_connections (id, provider, status, access_token, refresh_token, expires_at, scope, created_by)
                    VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?)
                    ON CONFLICT (id) DO UPDATE SET status = 'ACTIVE', access_token = EXCLUDED.access_token, refresh_token = EXCLUDED.refresh_token,
                        expires_at = EXCLUDED.expires_at, scope = EXCLUDED.scope, updated_at = now()
                    """, id, provider.id(), crypto.encrypt(answer.access()), answer.refresh() == null ? null : crypto.encrypt(answer.refresh()),
                    time(answer.expiresAt(asked)), answer.scope() == null ? provider.scopes() : answer.scope(), TenantContext.getCurrentUser());
            audit.record("CONFIG", "ACCOUNT_CONNECTED", "oauth_connection", id, Map.of("service", provider.id()));
            return new Outcome(id, null);
        });
    }

    // Use --------------------------------------------------------------------------------------------

    /** Checks that the connection exists and that its service allows to send tokens to this address. */
    public void check(UUID id, String url) {
        Tokens tokens = read(id, "").orElseThrow(() -> new OntologyException(ErrorCode.VALIDATION_FAILED, "The connection " + id + " does not exist"));
        OAuthProvider provider = providers.get(tokens.provider());
        if (!provider.apiOrigins().contains(OAuthProviders.origin(url))) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "A connection to " + provider.displayName() + " can be used for "
                    + String.join(", ", provider.apiOrigins()) + " only");
        }
    }

    /**
     * A token that is valid for at least a minute. One request at a time renews it; others wait and get the result.
     *
     * @param refused a token that the service did not accept although it looked valid, or null
     */
    public String accessToken(UUID id, String refused) {
        Tokens tokens = read(id, "").orElseThrow(() -> new ConnectorException("The connection of this data source no longer exists"));
        if (usable(tokens, refused)) return tokens.access();
        OAuthProvider provider = providers.get(tokens.provider());
        // The new state has to be stored even if this load fails, because the service may accept a refresh token only once
        String token = separate.execute(s -> {
            Tokens current = read(id, " FOR UPDATE").orElseThrow(() -> new ConnectorException("The connection of this data source no longer exists"));
            return usable(current, refused) ? current.access() : renew(current, provider);
        });
        if (token == null) throw new ConnectorException("The connection to " + provider.displayName() + " needs the consent of a person again");
        return token;
    }

    private boolean usable(Tokens tokens, String refused) {
        return tokens.status() == Status.ACTIVE && !tokens.access().equals(refused)
                && (tokens.expiresAt() == null || tokens.expiresAt().isAfter(clock.instant().plus(MARGIN)));
    }

    /** Returns the new token, or null if a person has to consent again. */
    private String renew(Tokens tokens, OAuthProvider provider) {
        if (tokens.status() == Status.NEEDS_AUTHORIZATION) return null;
        Instant asked = clock.instant();
        Answer answer = tokens.refresh() == null ? new Answer(null, null, null, null, "invalid_grant")
                : token(provider, new LinkedHashMap<>(Map.of("grant_type", "refresh_token", "refresh_token", tokens.refresh())));
        if (answer.error() != null) {
            jdbc.update("UPDATE oauth_connections SET status = 'NEEDS_AUTHORIZATION', updated_at = now() WHERE id = ?", tokens.id());
            notifications.notifyHolders(Permission.CONNECTORS_MANAGE, null, EventType.CONNECTION_EXPIRED, Map.of("service", provider.displayName()),
                    "/connectors", "connection:" + tokens.id());
            return null;
        }
        jdbc.update("UPDATE oauth_connections SET access_token = ?, refresh_token = COALESCE(?, refresh_token), expires_at = ?, updated_at = now() WHERE id = ?",
                crypto.encrypt(answer.access()), answer.refresh() == null ? null : crypto.encrypt(answer.refresh()), time(answer.expiresAt(asked)), tokens.id());
        return answer.access();
    }

    /** @param error set if the consent is gone; every other problem is an exception */
    private record Answer(String access, String refresh, Long seconds, String scope, String error) {
        Instant expiresAt(Instant asked) {
            return seconds == null ? null : asked.plusSeconds(seconds);
        }

        @Override
        public String toString() {
            return "Answer[error=" + error + "]";
        }
    }

    private Answer token(OAuthProvider provider, Map<String, String> form) {
        form.put("client_id", provider.clientId());
        form.put("client_secret", provider.clientSecret());
        OutboundHttp.Response response;
        try {
            response = http.postForm(provider.tokenUrl(), form, TIMEOUT);
        } catch (OntologyException e) {
            throw new ConnectorException(provider.displayName() + " did not answer the request for a token", e);
        }
        JsonNode body;
        try {
            body = mapper.readTree(response.body());
        } catch (JacksonException e) {
            throw new ConnectorException(provider.displayName() + " answered the request for a token with HTTP " + response.status());
        }
        String access = body.path("access_token").asString(""), error = body.path("error").asString("");
        if (response.ok() && !access.isEmpty()) {
            JsonNode scope = body.has("scope") ? body.path("scope") : body.path("scopes");
            return new Answer(access, body.path("refresh_token").asString(null), body.path("expires_in").isIntegralNumber() ? body.path("expires_in").asLong() : null,
                    scope.isArray() ? String.join(" ", scope.valueStream().map(v -> v.asString("")).toList()) : scope.asString(null), null);
        }
        if (CONSENT_GONE.contains(error)) return new Answer(null, null, null, null, error);
        // The answer can repeat what was sent, so only the code is taken over
        throw new ConnectorException(provider.displayName() + " refused the request for a token: HTTP " + response.status()
                + (error.matches("[a-z_]{1,40}") ? ", " + error : ""));
    }

    private Optional<Tokens> read(UUID id, String lock) {
        return jdbc.query("SELECT * FROM oauth_connections WHERE id = ?" + lock, (rs, i) -> new Tokens(rs.getObject("id", UUID.class), rs.getString("provider"),
                Status.valueOf(rs.getString("status")), crypto.decrypt(rs.getString("access_token")),
                rs.getString("refresh_token") == null ? null : crypto.decrypt(rs.getString("refresh_token")), instant(rs, "expires_at")), id).stream().findFirst();
    }

    @Override
    @Transactional
    public int reseal() {
        int changed = 0;
        for (String column : List.of("access_token", "refresh_token")) {
            for (Map.Entry<UUID, String> row : jdbc.query("SELECT id, " + column + " FROM oauth_connections WHERE " + column + " IS NOT NULL",
                    (rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2)))) {
                if (crypto.usesActiveKey(row.getValue())) continue;
                changed += jdbc.update("UPDATE oauth_connections SET " + column + " = ? WHERE id = ? AND " + column + " = ?",
                        crypto.encrypt(crypto.decrypt(row.getValue())), row.getKey(), row.getValue());
            }
        }
        return changed;
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String text) {
        return java.util.HexFormat.of().formatHex(digest(text));
    }

    private static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
