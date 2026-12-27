package com.nexoai.ontology.security;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AuthenticationIT extends IntegrationTest {

    private static final Map<String, String> XHR = Map.of("X-Requested-With", "nexo");

    private Api.Response login(String tenant, String email, String password) {
        return anonymous.post("/api/auth/login", Map.of("tenant", tenant, "email", email, "password", password));
    }

    private static String refreshToken(Api.Response response) {
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).contains("HttpOnly").contains("SameSite=Strict").contains("Path=/api/auth").contains("Secure");
        return cookie.substring(cookie.indexOf('=') + 1, cookie.indexOf(';'));
    }

    private Api.Response refresh(String token) {
        return anonymous.send("POST", "/api/auth/refresh", null,
                Map.of("X-Requested-With", "nexo", "Cookie", "nexo_refresh=" + token));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/ontology/object-types", "/api/v1/connectors", "/api/v1/audit", "/api/v1/me",
            "/api/admin/tenants", "/actuator/prometheus", "/actuator/env", "/graphiql", "/graphql"})
    void nothing_is_readable_without_credentials(String path) {
        Api.Response r = anonymous.get(path);
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.json().path("code").asString()).isEqualTo("UNAUTHENTICATED");
        assertThat(r.json().path("requestId").asString()).isNotBlank();
    }

    @Test
    void health_is_public_and_shows_no_details() {
        Api.Response r = anonymous.get("/actuator/health").expect(200);
        assertThat(r.json().has("components")).isFalse();
    }

    @Test
    void login_returns_a_session_and_failures_do_not_tell_why() {
        TestTenant t = newTenant();
        Api.Response ok = login(t.slug(), t.email().toUpperCase(), t.password()).expect(200);
        assertThat(ok.json().path("user").path("role").asString()).isEqualTo("OWNER");
        assertThat(ok.body()).doesNotContain(refreshToken(ok));

        String unknownTenant = login("nobody-here", t.email(), t.password()).expect(401).json().path("detail").asString();
        String unknownUser = login(t.slug(), "x@y.example", t.password()).expect(401).json().path("detail").asString();
        String wrongPassword = login(t.slug(), t.email(), "wrong").expect(401).json().path("detail").asString();
        assertThat(unknownUser).isEqualTo(wrongPassword).isEqualTo(unknownTenant);
    }

    @Test
    void repeated_failures_block_the_account() {
        TestTenant t = newTenant();
        for (int i = 0; i < 5; i++) login(t.slug(), t.email(), "wrong").expect(401);
        login(t.slug(), t.email(), t.password()).expect(429);
    }

    @Test
    void refresh_rotates_and_reuse_revokes_the_whole_session() {
        TestTenant t = newTenant();
        String first = refreshToken(login(t.slug(), t.email(), t.password()).expect(200));
        String second = refreshToken(refresh(first).expect(200));
        assertThat(second).isNotEqualTo(first);

        refresh(first).expect(401);    // someone else has a copy
        refresh(second).expect(401);   // so the session is over for everyone
    }

    @Test
    void refresh_needs_the_custom_header_and_logout_ends_the_session() {
        TestTenant t = newTenant();
        String token = refreshToken(login(t.slug(), t.email(), t.password()).expect(200));
        anonymous.send("POST", "/api/auth/refresh", null, Map.of("Cookie", "nexo_refresh=" + token)).expect(400);
        anonymous.send("POST", "/api/auth/logout", null,
                Map.of("X-Requested-With", "nexo", "Cookie", "nexo_refresh=" + token)).expect(204);
        refresh(token).expect(401);
        anonymous.send("POST", "/api/auth/refresh", null, XHR).expect(401);
    }

    @Test
    void weak_passwords_and_duplicate_workspaces_are_rejected() {
        TestTenant t = newTenant();
        anonymous.post("/api/auth/register", Map.of("tenant", "short-pw-" + t.slug(), "tenantName", "x",
                "email", "a@b.example", "password", "short")).expect(422);
        anonymous.post("/api/auth/register", Map.of("tenant", t.slug(), "tenantName", "x",
                "email", "a@b.example", "password", "correct-horse-battery")).expect(409);
        Api.Response invalid = anonymous.post("/api/auth/register", Map.of("tenant", "x")).expect(422);
        assertThat(invalid.json().path("errors").size()).isPositive();
    }

    @Test
    void forged_expired_and_misused_tokens_are_rejected() {
        TestTenant t = newTenant();
        var foreignKey = Keys.hmacShaKeyFor("another-secret-another-secret-another".getBytes(StandardCharsets.UTF_8));
        var ownKey = Keys.hmacShaKeyFor("integration-test-4f9a1c7be2d05863-integration-test".getBytes(StandardCharsets.UTF_8));
        for (var attempt : new Object[][]{
                {foreignKey, 60, "nexo-api", "nexo-ontology"},
                {ownKey, -60, "nexo-api", "nexo-ontology"},
                {ownKey, 60, "nexo-ws", "nexo-ontology"},
                {ownKey, 60, "nexo-api", "someone-else"}}) {
            String token = Jwts.builder().issuer((String) attempt[3]).audience().add((String) attempt[2]).and()
                    .subject(UUID.randomUUID().toString()).claim("name", t.email())
                    .claim("tenant", t.id().toString()).claim("role", "OWNER")
                    .expiration(Date.from(Instant.now().plusSeconds((int) attempt[1])))
                    .signWith((javax.crypto.SecretKey) attempt[0]).compact();
            anonymous.withToken(token).get("/api/v1/me").expect(401);
        }
        String ticket = t.api().post("/api/v1/me/ws-ticket", null).expect(200).json().path("ticket").asString();
        anonymous.withToken(ticket).get("/api/v1/me").expect(401);
    }

    @Test
    void changing_the_password_ends_all_sessions() {
        TestTenant t = newTenant();
        String session = refreshToken(login(t.slug(), t.email(), t.password()).expect(200));
        t.api().post("/api/v1/me/password", Map.of("currentPassword", "wrong", "newPassword", "new-correct-horse")).expect(422);
        t.api().post("/api/v1/me/password",
                Map.of("currentPassword", t.password(), "newPassword", "new-correct-horse")).expect(204);
        refresh(session).expect(401);
        login(t.slug(), t.email(), t.password()).expect(401);
        login(t.slug(), t.email(), "new-correct-horse").expect(200);
    }

    @Test
    void invitations_work_once_and_only_until_withdrawn() {
        TestTenant t = newTenant();
        var body = Map.of("email", "New.Person@Example.com", "role", "MEMBER");
        String token = t.api().post("/api/v1/invitations", body).expect(201).json().path("token").asString();
        anonymous.post("/api/auth/accept-invitation", Map.of("token", token, "password", "short")).expect(422);
        var accepted = anonymous.post("/api/auth/accept-invitation",
                Map.of("token", token, "password", "correct-horse-battery")).expect(200);
        assertThat(accepted.json().path("user").path("email").asString()).isEqualTo("new.person@example.com");
        assertThat(accepted.json().path("user").path("role").asString()).isEqualTo("MEMBER");
        anonymous.post("/api/auth/accept-invitation",
                Map.of("token", token, "password", "correct-horse-battery")).expect(404);

        String withdrawn = t.api().post("/api/v1/invitations", Map.of("email", "b@example.com", "role", "VIEWER"))
                .expect(201).json().path("token").asString();
        String id = t.api().get("/api/v1/invitations").expect(200).json().get(0).path("id").asString();
        t.api().delete("/api/v1/invitations/" + id).expect(204);
        anonymous.post("/api/auth/accept-invitation",
                Map.of("token", withdrawn, "password", "correct-horse-battery")).expect(404);
    }

    @Test
    void password_reset_by_an_administrator() {
        TestTenant t = newTenant();
        newUser(t, Role.MEMBER);
        var member = t.api().get("/api/v1/users").expect(200).json().valueStream()
                .filter(u -> u.path("role").asString().equals("MEMBER")).findFirst().orElseThrow();
        String token = t.api().post("/api/v1/users/" + member.path("id").asString() + "/password-reset", null)
                .expect(201).json().path("token").asString();
        anonymous.post("/api/auth/reset-password", Map.of("token", token, "password", "a-new-long-password")).expect(204);
        login(t.slug(), member.path("email").asString(), "a-new-long-password").expect(200);
        anonymous.post("/api/auth/reset-password", Map.of("token", token, "password", "a-new-long-password")).expect(404);
    }
}
