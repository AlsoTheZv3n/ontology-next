package com.nexoai.ontology.security;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationIT extends IntegrationTest {

    private static final Map<String, Object> OBJECT_TYPE = Map.of("apiName", "Customer", "displayName", "Customer",
            "properties", List.of(Map.of("apiName", "name", "displayName", "Name", "dataType", "STRING")));

    @Test
    void tenant_owners_cannot_reach_the_platform_area() {
        TestTenant t = newTenant();
        for (Api.Response r : List.of(
                t.api().get("/api/admin/tenants"),
                t.api().post("/api/admin/tenants", Map.of("slug", "x1", "name", "x", "plan", "FREE", "ownerEmail", "a@b.example")),
                t.api().get("/api/admin/tenants/" + t.id() + "/usage"),
                t.api().put("/api/admin/tenants/" + t.id() + "/plan", Map.of("plan", "ENTERPRISE")),
                t.api().put("/api/admin/tenants/" + t.id() + "/status", Map.of("active", false)),
                t.api().get("/api/admin/oauth-clients"),
                t.api().put("/api/admin/oauth-clients/salesforce", Map.of()),
                t.api().delete("/api/admin/oauth-clients/salesforce"),
                t.api().get("/actuator/prometheus"))) {
            assertThat(r.status()).isIn(401, 403);
        }
        assertThat(ownerJdbc.queryForObject("SELECT plan FROM tenants WHERE id = ?", String.class, t.id()))
                .isEqualTo("FREE");
    }

    @Test
    void platform_administrators_manage_workspaces_but_see_no_tenant_data() {
        Api operator = platformAdmin();
        String slug = "op-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode created = operator.post("/api/admin/tenants",
                Map.of("slug", slug, "name", "Acme", "plan", "PRO", "ownerEmail", "boss@acme.example")).expect(201).json();
        String id = created.path("tenant").path("id").asString();
        var owner = anonymous.post("/api/auth/accept-invitation", Map.of(
                "token", created.path("ownerInvitation").path("token").asString(),
                "password", "correct-horse-battery")).expect(200);
        assertThat(owner.json().path("user").path("role").asString()).isEqualTo("OWNER");

        operator.get("/api/v1/ontology/object-types").expect(401);
        operator.get("/api/admin/tenants/" + id + "/usage").expect(200);
        operator.put("/api/admin/tenants/" + id + "/status", Map.of("active", false)).expect(200);
        anonymous.post("/api/auth/login", Map.of("tenant", slug, "email", "boss@acme.example",
                "password", "correct-horse-battery")).expect(401);
    }

    @Test
    void metrics_need_the_scrape_token() {
        Api scraper = anonymous.withToken("scrape-9b1f7c3a5e2d4068-token");
        assertThat(scraper.get("/actuator/prometheus").expect(200).body()).contains("jvm_memory");
        scraper.get("/api/v1/me").expect(401);
        scraper.get("/actuator/env").expect(403);
    }

    @Test
    void roles_limit_what_a_user_can_do() {
        TestTenant t = newTenant();
        Api viewer = newUser(t, Role.VIEWER), member = newUser(t, Role.MEMBER), admin = newUser(t, Role.ADMIN);
        Map<String, Object> object = Map.of("objectType", "Customer", "properties", Map.of("name", "Acme"));
        String create = "mutation($objectType: String!, $properties: JSON!) { createObject(objectType: $objectType, properties: $properties) { id } }";
        String delete = "mutation($id: ID!) { deleteObject(objectId: $id) }";

        viewer.post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(403);
        member.post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(403);
        admin.post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(201);
        viewer.get("/api/v1/ontology/object-types").expect(200);

        Api.Response denied = viewer.graphql(create, object).expect(200);
        assertThat(denied.json().at("/errors/0/extensions/code").asString()).isEqualTo("FORBIDDEN");
        String id = member.graphql(create, object).data("createObject").path("id").asString();
        assertThat(member.graphql(delete, Map.of("id", id)).hasGraphQlErrors()).isTrue();
        admin.graphql(delete, Map.of("id", id)).data("deleteObject");

        viewer.get("/api/v1/audit").expect(403);
        member.get("/api/v1/users").expect(403);
        member.post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of("objects:read"))).expect(403);
        admin.get("/api/v1/users").expect(200);
    }

    @Test
    void admins_cannot_promote_to_owner_and_the_last_owner_stays() {
        TestTenant t = newTenant();
        Api admin = newUser(t, Role.ADMIN);
        JsonNode users = t.api().get("/api/v1/users").expect(200).json();
        String ownerId = id(users, "OWNER"), adminId = id(users, "ADMIN");

        admin.patch("/api/v1/users/" + adminId, Map.of("role", "OWNER")).expect(403);
        admin.patch("/api/v1/users/" + ownerId, Map.of("active", false)).expect(403);
        admin.post("/api/v1/users/" + ownerId + "/password-reset", null).expect(403);
        admin.post("/api/v1/invitations", Map.of("email", "o@example.com", "role", "OWNER")).expect(403);

        t.api().patch("/api/v1/users/" + ownerId, Map.of("role", "MEMBER")).expect(409);
        t.api().patch("/api/v1/users/" + ownerId, Map.of("active", false)).expect(409);
        t.api().patch("/api/v1/users/" + adminId, Map.of("role", "OWNER")).expect(200);
        t.api().patch("/api/v1/users/" + ownerId, Map.of("role", "MEMBER")).expect(200);
    }

    private static String id(JsonNode users, String role) {
        return users.valueStream().filter(u -> u.path("role").asString().equals(role))
                .findFirst().orElseThrow().path("id").asString();
    }

    @Test
    void api_keys_are_limited_to_their_scopes_and_lifetime() {
        TestTenant t = newTenant();
        t.api().post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(201);
        JsonNode created = t.api().post("/api/v1/api-keys", Map.of("name", "reader", "scopes", List.of("schema:read"),
                "expiresAt", OffsetDateTime.now().plusDays(1).toString())).expect(201).json();
        String secret = created.path("secret").asString();
        String id = created.path("key").path("id").asString();
        Api key = anonymous.withToken(secret);

        assertThat(key.get("/api/v1/ontology/object-types").expect(200).json().size()).isEqualTo(1);
        key.post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(403);
        key.get("/api/v1/api-keys").expect(403);
        key.post("/api/v1/me/erase", Map.of("confirm", "DELETE MY DATA")).expect(403);
        assertThat(t.api().get("/api/v1/api-keys").expect(200).body()).doesNotContain(secret).contains("reader");
        assertThat(ownerJdbc.queryForObject("SELECT key_hash FROM api_keys WHERE id = ?::uuid", String.class, id))
                .doesNotContain(secret).hasSize(64);

        ownerJdbc.update("UPDATE api_keys SET expires_at = now() - interval '1 second' WHERE id = ?::uuid", id);
        key.get("/api/v1/ontology/object-types").expect(401);
        ownerJdbc.update("UPDATE api_keys SET expires_at = NULL WHERE id = ?::uuid", id);
        key.get("/api/v1/ontology/object-types").expect(200);
        t.api().delete("/api/v1/api-keys/" + id).expect(204);
        key.get("/api/v1/ontology/object-types").expect(401);
    }

    @Test
    void api_keys_cannot_exceed_their_creator() {
        TestTenant t = newTenant();
        Api admin = newUser(t, Role.ADMIN);
        admin.post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of("tenant:manage"))).expect(403);
        admin.post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of("platform:admin"))).expect(422);
        admin.post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of())).expect(422);
    }

    @Test
    void a_key_does_not_work_for_another_tenant() {
        TestTenant a = newTenant(), b = newTenant();
        String secret = a.api().post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of("schema:read")))
                .expect(201).json().path("secret").asString();
        String forged = secret.replace(a.id().toString().replace("-", ""), b.id().toString().replace("-", ""));
        assertThat(forged).isNotEqualTo(secret);
        anonymous.withToken(forged).get("/api/v1/ontology/object-types").expect(401);
    }

    @Test
    void actions_are_logged_with_the_person_who_ran_them() {
        TestTenant t = newTenant();
        t.api().post("/api/v1/ontology/object-types", OBJECT_TYPE).expect(201);
        t.api().graphql("""
                mutation { registerActionType(input: {apiName: "rename", displayName: "Rename",
                    targetObjectType: "Customer", operation: CREATE}) { id } }""", Map.of()).data("registerActionType");
        assertThat(t.api().graphql("mutation { executeAction(actionType: \"rename\", params: {name: \"x\"}) { success } }",
                Map.of()).data("executeAction").path("success").asBoolean()).isTrue();
        JsonNode log = t.api().graphql("{ getActionLog { performedBy } }", Map.of()).data("getActionLog");
        assertThat(log.get(0).path("performedBy").asString()).isEqualTo(t.email());
    }
}
