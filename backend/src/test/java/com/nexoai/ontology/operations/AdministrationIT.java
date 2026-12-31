package com.nexoai.ontology.operations;

import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AdministrationIT extends IntegrationTest {

    @Test
    void templates_install_completely_and_only_once() {
        JsonNode all = newTenant().api().get("/api/v1/templates").expect(200).json();
        assertThat(all.valueStream().map(t -> t.path("id").asString())).contains("crm", "finance", "helpdesk", "invoicing");
        for (JsonNode template : all) {
            Api api = newTenant().api();
            String path = "/api/v1/templates/" + template.path("id").asString();
            assertThat(template.path("installedVersion").isNull() || !template.has("installedVersion")).isTrue();
            JsonNode installed = api.post(path + "/install", null).expect(200).json();
            assertThat(installed.path("created").size()).as(installed.toString()).isEqualTo(template.path("objectTypes").asInt() + template.path("linkTypes").asInt()
                    + template.path("metrics").asInt());
            assertThat(api.post(path + "/install", null).expect(200).json().path("created").size()).isZero();
            api.get("/api/v1/templates").json().forEach(t -> assertThat(t.path("installedVersion").asInt()).isEqualTo(t.path("id").equals(template.path("id")) ? t.path("version").asInt() : 0));
            // What the agent reads
            JsonNode schema = api.get(path).expect(200).json().path("schema");
            schema.path("objectTypes").forEach(type -> {
                assertThat(type.path("description").asString("")).as(type.path("apiName").asString()).isNotBlank();
                if (template.path("id").asString().equals("finance")) type.path("properties").forEach(p ->
                        assertThat(p.path("description").asString("")).as(type.path("apiName").asString() + "." + p.path("apiName").asString()).isNotBlank());
            });
        }
        newTenant().api().post("/api/v1/templates/nope/install", null).expect(404);
    }

    @Test
    void a_template_does_not_change_what_exists() {
        TestTenant tenant = newTenant();
        Workspace w = new Workspace(tenant.api());
        w.type("Company", "name:STRING", "employees:STRING");
        assertThat(tenant.api().post("/api/v1/templates/crm/install", null).expect(409).body()).contains("Company.employees is STRING, not INTEGER");
        assertThat(tenant.api().get("/api/v1/ontology/object-types").json().size()).isEqualTo(1);
    }

    @Test
    void the_audit_trail_can_be_filtered_and_exported() {
        TestTenant tenant = newTenant();
        Workspace w = new Workspace(tenant.api());
        w.type("Thing", "name:STRING");
        String source = tenant.api().post("/api/v1/connectors", Map.of("apiName", "in", "connectorType", "PUSH", "targetObjectType", "Thing")).expect(201).json().path("id").asString();
        tenant.api().post("/api/v1/invitations", Map.of("email", "=cmd@x.example", "role", "VIEWER")).expect(201);
        JsonNode events = tenant.api().get("/api/v1/audit?resourceId=" + source).expect(200).json();
        assertThat(events.size()).isPositive();
        assertThat(events.valueStream()).allMatch(e -> e.path("resourceId").asString().equals(source) && e.path("actor").asString().equals(tenant.email()));
        assertThat(tenant.api().get("/api/v1/audit?category=NOPE").json().size()).isZero();
        assertThat(tenant.api().get("/api/v1/audit?limit=1").json().size()).isEqualTo(1);
        tenant.api().get("/api/v1/audit?from=yesterday").expect(400);
        var csv = tenant.api().get("/api/v1/audit/export").expect(200);
        assertThat(csv.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/csv");
        assertThat(csv.body()).startsWith("id,createdAt,category,type,actor").contains(source).doesNotContain("\n=");
    }

    @Test
    void lineage_and_usage() {
        TestTenant tenant = newTenant();
        Workspace w = new Workspace(tenant.api());
        w.type("Thing", "name:STRING", "size:INTEGER");
        String id = w.object("Thing", Map.of("name", "a", "size", 1));
        tenant.api().patch("/api/v1/objects/" + id, Map.of("name", "b")).expect(200);
        JsonNode name = tenant.api().get("/api/v1/lineage/" + id + "/name").expect(200).json();
        assertThat(name.valueStream().map(e -> e.path("newValue").asString())).isEqualTo(List.of("b", "a"));
        assertThat(name.at("/0/oldValue").asString()).isEqualTo("a");
        assertThat(tenant.api().get("/api/v1/lineage/" + id).json().size()).isEqualTo(3);
        tenant.api().get("/api/v1/lineage/" + UUID.randomUUID()).expect(404);
        newTenant().api().get("/api/v1/lineage/" + id).expect(404);
        assertThat(tenant.api().get("/api/v1/billing/usage").expect(200).json().path("tenantId").asString()).isEqualTo(tenant.id().toString());
        assertThat(platformAdmin().get("/api/admin/tenants/" + tenant.id() + "/usage").expect(200).json().at("/current/objects").asInt()).isEqualTo(1);
    }
}
