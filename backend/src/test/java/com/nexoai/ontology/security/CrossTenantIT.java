package com.nexoai.ontology.security;

import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Ids of one tenant mean nothing to another, on every endpoint and every GraphQL field that takes one. */
class CrossTenantIT extends IntegrationTest {

    /** Paths whose variable is no id of tenant data. */
    private static final List<String> SHARED = List.of("/api/v1/connector-catalog/", "/api/v1/templates/", "/api/admin/",
            "/api/v1/ontology/object-types/{objectTypeId}/properties");

    @Autowired
    RequestMappingHandlerMapping requestMappingHandlerMapping;

    /** One row per table of tenant A, so that an unprotected lookup would find something. */
    private Map<String, UUID> rowsOf(TestTenant a) {
        Workspace w = new Workspace(a.api());
        String customer = w.type("Customer", "name:STRING"), order = w.type("Order", "no:STRING");
        w.linkType("placed", customer, order, "ONE_TO_MANY");
        String c = w.object("Customer", Map.of("name", "Alpha")), o = w.object("Order", Map.of("no", "1"));
        Map<String, UUID> ids = new LinkedHashMap<>();
        ids.put("object", UUID.fromString(c));
        ids.put("other", UUID.fromString(o));
        ids.put("link", UUID.fromString(w.link("placed", c, o)));
        ids.put("objectType", UUID.fromString(customer));
        ids.put("linkType", ownerJdbc.queryForObject("SELECT id FROM link_types WHERE tenant_id = ?", UUID.class, a.id()));
        ids.put("user", ownerJdbc.queryForObject("SELECT id FROM tenant_users WHERE tenant_id = ?", UUID.class, a.id()));
        a.api().post("/api/v1/invitations", Map.of("email", "x@y.example", "role", "MEMBER")).expect(201);
        ids.put("invitation", ownerJdbc.queryForObject("SELECT id FROM user_tokens WHERE tenant_id = ?", UUID.class, a.id()));
        ids.put("apiKey", UUID.fromString(a.api().post("/api/v1/api-keys", Map.of("name", "k", "scopes", List.of("objects:read"))).json().at("/key/id").asString()));
        ids.put("dashboard", insert("dashboards (tenant_id, name) VALUES (?, 'd')", a));
        ids.put("workflow", insert("workflows (tenant_id, name, trigger_type) VALUES (?, 'w', 'MANUAL')", a));
        ids.put("run", ownerJdbc.queryForObject("INSERT INTO workflow_runs (tenant_id, workflow_id, status) VALUES (?, ?, 'WAITING') RETURNING id", UUID.class, a.id(), ids.get("workflow")));
        ids.put("search", insert("saved_searches (tenant_id, user_email, name, query) VALUES (?, 'x', 's', '{}')", a));
        ids.put("export", insert("data_transfers (tenant_id, status) VALUES (?, 'COMPLETED')", a));
        ids.put("notification", insert("notifications (tenant_id, user_email, type, title) VALUES (?, 'x', 'T', 't')", a));
        ids.put("dataSource", insert("data_source_definitions (tenant_id, api_name, display_name, connector_type, config, is_active) VALUES (?, 'd', 'd', 'PUSH', '{}', false)", a));
        ids.put("deadLetter", insert("cdc_dead_letter_queue (tenant_id, stream_key, event_data) VALUES (?, 's', '{}')", a));
        ids.put("job", insert("jobs (tenant_id, type, status) VALUES (?, 'NONE', 'DEAD')", a));
        ids.put("session", insert("agent_sessions (tenant_id, created_by) VALUES (?, 'x')", a));
        ids.put("actionType", insert("action_types (tenant_id, api_name, display_name, target_object_type_id) SELECT ?, 'close', 'c', '" + customer + "'", a));
        ids.put("action", insert("action_log (tenant_id, action_type_id, object_id, performed_by, status, object_version) SELECT ?, '" + ids.get("actionType") + "', '" + c + "', 'x', 'PENDING_APPROVAL', 1", a));
        ids.put("decision", insert("resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type, confidence) SELECT ?, '" + customer + "', '" + c + "', '" + o + "', 'EXACT', 0.99", a));
        return ids;
    }

    private UUID insert(String statement, TestTenant tenant) {
        return ownerJdbc.queryForObject("INSERT INTO " + statement + " RETURNING id", UUID.class, tenant.id());
    }

    private Map<String, Long> versions(TestTenant tenant) {
        Map<String, Long> hashes = new LinkedHashMap<>();
        ownerJdbc.queryForList("SELECT table_name FROM information_schema.columns WHERE column_name = 'tenant_id' AND table_schema = 'public' AND table_name <> 'jobs' ORDER BY 1", String.class)
                .forEach(table -> hashes.put(table, ownerJdbc.queryForObject("SELECT COALESCE(sum(hashtext(t::text)::bigint), 0) FROM " + table + " t WHERE tenant_id = ?", Long.class, tenant.id())));
        return hashes;
    }

    private void assertUnchanged(TestTenant tenant, Map<String, Long> before) {
        Map<String, Long> now = versions(tenant);
        assertThat(now.keySet().stream().filter(table -> !now.get(table).equals(before.get(table)))).as("changed tables of the other tenant").isEmpty();
    }

    @Test
    void rest() {
        TestTenant a = newTenant(), b = newTenant();
        Map<String, UUID> ids = rowsOf(a);
        ownerJdbc.update("UPDATE ontology_objects SET embedded_at = now() WHERE tenant_id = ?", a.id());
        Map<String, Long> before = versions(a);
        List<String> leaks = new ArrayList<>();
        int checked = 0;
        for (var mapping : requestMappingHandlerMapping.getHandlerMethods().entrySet()) {
            String path = mapping.getKey().getPatternValues().iterator().next();
            if (!path.startsWith("/api/") || SHARED.stream().anyMatch(path::startsWith)
                    || java.util.Arrays.stream(mapping.getValue().getMethodParameters()).noneMatch(p -> p.hasParameterAnnotation(PathVariable.class))) continue;
            String method = mapping.getKey().getMethodsCondition().getMethods().iterator().next().name();
            for (var id : ids.entrySet()) {
                String url = path.replaceAll("\\{[^}]+}", id.getValue().toString());
                Api.Response r = b.api().send(method, url, method.equals("GET") || method.equals("DELETE") ? null : Map.of("name", "stolen", "content", "x"), Map.of());
                boolean empty = r.status() == 200 && (r.body().equals("[]") || r.body().isEmpty() || r.body().contains("\"watching\"")) || r.status() == 204;
                if (r.status() < 400 && !empty || r.status() >= 500) leaks.add(method + " " + path + " with " + id.getKey() + " -> " + r.status() + " " + r.body());
                checked++;
            }
        }
        assertThat(checked).isGreaterThan(400);
        assertThat(leaks).isEmpty();
        assertUnchanged(a, before);
    }

    @Test
    void graphql() {
        TestTenant a = newTenant(), b = newTenant();
        Map<String, UUID> ids = rowsOf(a);
        new Workspace(b.api()).type("Customer", "name:STRING");
        String object = ids.get("object").toString(), other = ids.get("other").toString();
        Map<String, Long> before = versions(a);
        for (String field : List.of(
                "getObject(id: \"%s\") { id }", "traverseLinks(objectId: \"%s\", linkType: \"placed\") { id }", "loadObjectGraph(rootObjectId: \"%s\") { nodes { id } }",
                "findPath(fromObjectId: \"%s\", toObjectId: \"" + other + "\") { id }", "getObjectHistory(objectId: \"%s\") { id }",
                "getObjectAsOf(objectId: \"%s\", asOf: \"2999-01-01T00:00:00Z\") { id }", "getActionLog(objectId: \"%s\") { id }")) {
            var r = b.api().graphql("{ x: " + field.formatted(object) + " }", Map.of());
            assertThat(r.hasGraphQlErrors() || r.json().at("/data/x").isNull() || r.json().at("/data/x").isEmpty()).as(field + r.body()).isTrue();
        }
        assertThat(b.api().graphql("{ diffObject(objectId: \"" + object + "\", from: \"2000-01-01T00:00:00Z\", to: \"2999-01-01T00:00:00Z\") { added } }", Map.of())
                .data("diffObject").path("added").size()).isZero();
        for (String field : List.of("updateObject(objectId: \"%s\", properties: {name: \"x\"}) { id }", "deleteObject(objectId: \"%s\")",
                "createLink(linkType: \"placed\", sourceId: \"%s\", targetId: \"" + other + "\") { id }", "deleteLink(linkType: \"placed\", sourceId: \"%s\", targetId: \"" + other + "\")",
                "executeAction(actionType: \"close\", objectId: \"%s\", params: {}) { status }")) {
            assertThat(b.api().graphql("mutation { " + field.formatted(object) + " }", Map.of()).hasGraphQlErrors()).as(field).isTrue();
        }
        assertThat(b.api().graphql("mutation { decideAction(id: \"" + ids.get("action") + "\", approved: true) { status } }", Map.of()).hasGraphQlErrors()).isTrue();
        assertThat(b.api().graphql("mutation { confirmAgentAction(sessionId: \"" + ids.get("session") + "\", approvalId: \"" + ids.get("action")
                + "\", approved: true) { status } }", Map.of()).hasGraphQlErrors()).isTrue();
        assertUnchanged(a, before);
    }
}
