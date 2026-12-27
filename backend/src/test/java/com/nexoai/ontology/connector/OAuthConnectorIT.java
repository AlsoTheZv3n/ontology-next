package com.nexoai.ontology.connector;

import com.nexoai.ontology.core.connector.oauth.OAuthConnections;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.StubServer.Answer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class OAuthConnectorIT extends ConnectorTest {

    @Autowired
    OAuthConnections connections;

    private final StubServer server = new StubServer();
    private final AtomicInteger issued = new AtomicInteger();
    private volatile int lifetime = 1800;
    private volatile boolean consentGone;
    private String service;

    /** A service whose access tokens are counted up; only the latest one is valid. */
    @BeforeEach
    void service() {
        service = "stub-" + UUID.randomUUID().toString().substring(0, 8);
        platformAdmin().put("/api/admin/oauth-clients/" + service, Map.of("displayName", "Stub", "clientId", "client-1", "clientSecret", "CLIENT-SECRET",
                "authUrl", "https://stub.example/authorize?x=1", "tokenUrl", server.url("/token"), "scopes", "read write", "apiOrigins", List.of(server.url("/ignored")))).expect(200);
        server.answer(r -> {
            if (r.path().equals("/token")) {
                if (consentGone) return new Answer(400, "{\"error\": \"invalid_grant\", \"error_description\": \"REFRESH-TOKEN-" + issued.get() + " is gone\"}", Map.of());
                int n = issued.incrementAndGet();
                return new Answer(200, "{\"access_token\": \"ACCESS-TOKEN-%d\", \"refresh_token\": \"REFRESH-TOKEN-%d\", \"expires_in\": %d, \"scopes\": [\"read\"]}".formatted(n, n, lifetime), Map.of());
            }
            if (!("Bearer ACCESS-TOKEN-" + issued.get()).equals(r.headers().get("authorization"))) return new Answer(401, "{}", Map.of());
            return new Answer(200, fixture(r.path().contains("after=153") ? "contacts-2" : "contacts-1"), Map.of());
        });
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static String fixture(String name) {
        try (var in = OAuthConnectorIT.class.getResourceAsStream("/hubspot/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Consent(Map<String, String> parameters, String cookie) {}

    private Consent begin(Api api, String connectionId) {
        Map<String, Object> body = new HashMap<>(Map.of("service", service));
        if (connectionId != null) body.put("connectionId", connectionId);
        Api.Response r = api.post("/api/v1/connections/authorize", body).expect(200);
        String cookie = r.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(cookie).contains("HttpOnly").contains("SameSite=Lax").contains("Path=/api/v1/oauth/callback");
        String url = r.json().path("url").asString();
        assertThat(url).startsWith("https://stub.example/authorize?x=1&");
        return new Consent(parameters(URI.create(url).getRawQuery()), cookie.substring(0, cookie.indexOf(';')));
    }

    private static Map<String, String> parameters(String form) {
        Map<String, String> values = new HashMap<>();
        for (String pair : form.split("&")) values.put(pair.substring(0, pair.indexOf('=')), URLDecoder.decode(pair.substring(pair.indexOf('=') + 1), StandardCharsets.UTF_8));
        return values;
    }

    /** The browser comes back; returns the query of the page it ends on. */
    private String end(String query, String cookie) {
        Api.Response r = anonymous.send("GET", "/api/v1/oauth/callback?" + query, null, cookie == null ? Map.of() : Map.of("Cookie", cookie)).expect(302);
        String location = r.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith("https://app.nexo.example/connectors?");
        return location.substring(location.indexOf('?') + 1);
    }

    private String connect() {
        Consent consent = begin(tenant.api(), null);
        String result = end("code=CODE-1&state=" + consent.parameters().get("state"), consent.cookie());
        assertThat(result).startsWith("connected=");
        return result.substring("connected=".length());
    }

    private JsonNode connection(String id) {
        return tenant.api().get("/api/v1/connections").expect(200).json().valueStream().filter(c -> c.path("id").asString().equals(id)).findFirst().orElseThrow();
    }

    /** Configured as the catalog proposes for HubSpot, with the address of the stub. */
    private String contacts(String connection) {
        w.type("Contact", "firstName:STRING", "lastName:STRING", "email:STRING");
        JsonNode entry = tenant.api().get("/api/v1/connector-catalog/hubspot").expect(200).json();
        assertThat(entry.path("ready").asBoolean()).isFalse();
        ObjectNode config = (ObjectNode) entry.at("/configSchema/preset").deepCopy();
        config.put("oauthConnectionId", connection).put("url", server.url("/crm/v3/objects/contacts"));
        return tenant.api().post("/api/v1/connectors", Map.of("apiName", "hubspot", "connectorType", entry.path("connectorType").asString(), "targetObjectType", "Contact",
                "config", config, "columnMapping", Map.of("properties.firstname", "firstName", "properties.lastname", "lastName", "properties.email", "email")))
                .expect(201).json().path("id").asString();
    }

    @Test
    void from_the_consent_to_the_objects(CapturedOutput output) throws Exception {
        Consent consent = begin(tenant.api(), null);
        assertThat(consent.parameters()).containsEntry("response_type", "code").containsEntry("client_id", "client-1").containsEntry("scope", "read write")
                .containsEntry("redirect_uri", "https://app.nexo.example/api/v1/oauth/callback").containsEntry("code_challenge_method", "S256");
        String connection = end("code=CODE%2F1&state=" + consent.parameters().get("state"), consent.cookie()).substring("connected=".length());
        Map<String, String> asked = parameters(server.requests().getFirst().body());
        assertThat(asked).containsEntry("grant_type", "authorization_code").containsEntry("code", "CODE/1").containsEntry("client_secret", "CLIENT-SECRET")
                .containsEntry("redirect_uri", "https://app.nexo.example/api/v1/oauth/callback");
        assertThat(Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(asked.get("code_verifier").getBytes())))
                .isEqualTo(consent.parameters().get("code_challenge"));
        assertThat(connection(connection).path("status").asString()).isEqualTo("ACTIVE");
        assertThat(connection(connection).path("scope").asString()).isEqualTo("read");
        assertThat(connection(connection).path("createdBy").asString()).isEqualTo(tenant.email());

        String source = contacts(connection);
        assertRun(sync(source), "SUCCESS", 3, 0, 0, 0, 0);
        assertThat(server.requests().stream().map(StubServer.Request::path).filter(p -> p.startsWith("/crm")))
                .containsExactly("/crm/v3/objects/contacts?limit=100", "/crm/v3/objects/contacts?limit=100&after=153");
        assertThat(w.values(w.search("Contact", "sort: {property: \"lastName\"}"), "lastName")).containsExactly("Brunner", "Graf", "Keller");
        assertThat(tenant.api().delete("/api/v1/connections/" + connection).expect(409).body()).contains("hubspot");

        String visible = tenant.api().get("/api/v1/connections").body() + tenant.api().get("/api/v1/connectors").body() + tenant.api().get("/api/v1/audit").body()
                + tenant.api().get("/api/v1/connections/services").body() + platformAdmin().get("/api/admin/oauth-clients").body()
                + tenant.api().get("/api/v1/connectors/" + source + "/runs").body() + output;
        assertThat(visible).doesNotContain("ACCESS-TOKEN").doesNotContain("REFRESH-TOKEN").doesNotContain("CLIENT-SECRET").doesNotContain(asked.get("code_verifier"));
        assertThat(ownerJdbc.queryForObject("SELECT string_agg(c::text, '') FROM oauth_connections c", String.class)).doesNotContain("TOKEN");
        assertThat(ownerJdbc.queryForObject("SELECT string_agg(c::text, '') FROM connector_oauth_clients c", String.class)).doesNotContain("CLIENT-SECRET");

        tenant.api().delete("/api/v1/connectors/" + source).expect(204);
        tenant.api().delete("/api/v1/connections/" + connection).expect(204);
        assertThat(tenant.api().get("/api/v1/connections").json().size()).isZero();
    }

    @Test
    void a_token_is_renewed_before_it_expires_and_by_one_request_only() throws Exception {
        lifetime = 30;   // less than the margin for different clocks
        UUID id = UUID.fromString(connect());
        lifetime = 1800;
        List<Future<String>> tokens = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) tokens.add(pool.submit(() -> TenantContext.callAs(tenant.id(), "system:sync", () -> connections.accessToken(id, null))));
        }
        for (Future<String> token : tokens) assertThat(token.get()).isEqualTo("ACCESS-TOKEN-2");
        assertThat(issued.get()).isEqualTo(2);
        assertThat(parameters(server.requests().getLast().body())).containsEntry("grant_type", "refresh_token").containsEntry("refresh_token", "REFRESH-TOKEN-1");
    }

    @Test
    void a_token_that_the_service_refuses_is_renewed_once() {
        String source = contacts(connect());
        issued.incrementAndGet();   // the service no longer accepts the token it gave
        assertRun(sync(source), "SUCCESS", 3, 0, 0, 0, 0);
        assertThat(issued.get()).isEqualTo(3);

        server.enqueue(401, "{}");
        server.enqueue(200, "{\"access_token\": \"ACCESS-TOKEN-X\"}");
        server.enqueue(401, "{}");
        assertThat(sync(source).path("error").asString()).isEqualTo("The API answered with HTTP 401");
    }

    @Test
    void a_withdrawn_consent_is_reported_and_can_be_given_again() {
        Api admin = newUser(tenant, Role.ADMIN);
        String connection = connect(), source = contacts(connection);
        consentGone = true;
        issued.incrementAndGet();
        JsonNode run = sync(source);
        assertThat(run.path("status").asString()).isEqualTo("FAILED");
        assertThat(run.path("error").asString()).isEqualTo("The connection to Stub needs the consent of a person again");
        assertThat(connection(connection).path("status").asString()).isEqualTo("NEEDS_AUTHORIZATION");
        sync(source);
        eventually(() -> admin.get("/api/v1/notifications?unreadOnly=true").json().valueStream().map(n -> n.path("title").asString())
                .filter("The connection to Stub needs your consent again"::equals).count() == 1);

        consentGone = false;
        Consent again = begin(tenant.api(), connection);
        assertThat(end("code=C&state=" + again.parameters().get("state"), again.cookie())).isEqualTo("connected=" + connection);
        assertThat(connection(connection).path("status").asString()).isEqualTo("ACTIVE");
        assertThat(sync(source).path("status").asString()).isEqualTo("SUCCESS");
    }

    @Test
    void a_consent_belongs_to_the_browser_that_started_it() {
        Consent consent = begin(tenant.api(), null);
        String state = consent.parameters().get("state");
        assertThat(end("code=C&state=" + state, null)).isEqualTo("connectionError=expired");       // another browser
        assertThat(end("code=C&state=" + state, consent.cookie())).isEqualTo("connectionError=expired");   // used up by the attempt
        assertThat(end("code=C&state=nonsense", consent.cookie())).isEqualTo("connectionError=expired");
        assertThat(end("code=C", consent.cookie())).isEqualTo("connectionError=expired");

        Consent refused = begin(tenant.api(), null);
        assertThat(end("error=access_denied&state=" + refused.parameters().get("state"), refused.cookie())).isEqualTo("connectionError=denied");
        Consent late = begin(tenant.api(), null);
        ownerJdbc.update("UPDATE oauth_states SET created_at = now() - interval '11 minutes' WHERE tenant_id = ?", tenant.id());
        assertThat(end("code=C&state=" + late.parameters().get("state"), late.cookie())).isEqualTo("connectionError=expired");
        server.enqueue(500, "oops");
        Consent failing = begin(tenant.api(), null);
        assertThat(end("code=C&state=" + failing.parameters().get("state"), failing.cookie())).isEqualTo("connectionError=failed");
        assertThat(tenant.api().get("/api/v1/connections").json().size()).isZero();
    }

    @Test
    void tokens_go_to_the_service_only() {
        String connection = connect();
        w.type("Thing", "name:STRING");
        Map<String, Object> source = new HashMap<>(Map.of("apiName", "x", "connectorType", "REST_API", "targetObjectType", "Thing"));
        try (StubServer other = new StubServer()) {
            source.put("config", Map.of("url", other.url("/steal"), "idField", "id", "oauthConnectionId", connection));
            assertThat(tenant.api().post("/api/v1/connectors", source).expect(422).body()).contains("can be used for " + server.url(""));
            assertThat(other.requests()).isEmpty();
        }
        source.put("config", Map.of("url", server.url("/x"), "idField", "id", "oauthConnectionId", connection, "authToken", "y"));
        tenant.api().post("/api/v1/connectors", source).expect(422);

        TestTenant foreign = newTenant();
        foreign.api().post("/api/v1/ontology/object-types", Map.of("apiName", "Thing", "displayName", "Thing")).expect(201);
        source.put("config", Map.of("url", server.url("/x"), "idField", "id", "oauthConnectionId", connection));
        assertThat(foreign.api().post("/api/v1/connectors", source).expect(422).body()).contains("does not exist");
        foreign.api().post("/api/v1/connections/authorize", Map.of("service", service, "connectionId", connection)).expect(404);
        foreign.api().delete("/api/v1/connections/" + connection).expect(404);
    }

    @Test
    void the_operator_registers_services() {
        Api operator = platformAdmin();
        JsonNode hubspot = operator.put("/api/admin/oauth-clients/hubspot", Map.of("clientId", "c", "clientSecret", "HS-SECRET")).expect(200).json();
        assertThat(hubspot.path("tokenUrl").asString()).startsWith("https://api.hubapi.com/");
        assertThat(hubspot.has("clientSecret")).isFalse();
        assertThat(tenant.api().get("/api/v1/connector-catalog/hubspot").json().path("ready").asBoolean()).isTrue();
        operator.put("/api/admin/oauth-clients/hubspot", Map.of("scopes", "tickets")).expect(200);   // keeps the secret
        operator.put("/api/admin/oauth-clients/hubspot", Map.of("tokenUrl", "https://evil.example/token")).expect(422);
        operator.delete("/api/admin/oauth-clients/hubspot").expect(204);
        operator.put("/api/admin/oauth-clients/new", Map.of("clientId", "c", "clientSecret", "s")).expect(422);
        operator.put("/api/admin/oauth-clients/new", Map.of("clientId", "c", "clientSecret", "s", "authUrl", "http://a.example", "tokenUrl", "https://a.example", "apiOrigins", List.of("https://a.example"))).expect(422);
        connect();
        operator.delete("/api/admin/oauth-clients/" + service).expect(409);
        tenant.api().get("/api/admin/oauth-clients").expect(401);   // a token of a workspace
        tenant.api().post("/api/v1/connections/authorize", Map.of("service", "nope")).expect(404);
        newUser(tenant, Role.VIEWER).post("/api/v1/connections/authorize", Map.of("service", service)).expect(403);
    }
}
