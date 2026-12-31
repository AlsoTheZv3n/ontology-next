package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class ErasureIT extends IntegrationTest {

    private static final String ANN = "ann@example.ch";

    @Autowired
    ObjectWriter writer;
    @Autowired
    SchemaCatalog schema;
    @Autowired
    TransactionTemplate transaction;

    private static Map<String, Object> ann() {
        return Map.of("name", "Ann Muster", "email", ANN, "phone", "+41 79 123 45 67", "segment", "gold",
                "contacts", Map.of("backup", Map.of("email", ANN, "name", "Ann"), "main", Map.of("name", "Bob")));
    }

    private static Workspace customers(TestTenant tenant) {
        Workspace w = new Workspace(tenant.api());
        w.type("Customer", "name:STRING*", "email:STRING", "phone:STRING", "segment:STRING", "contacts:JSON");
        return w;
    }

    /** Every text and JSON column of every table, as the owner of the database sees them. */
    private List<String> tablesContaining(String text, TestTenant tenant) {
        List<String> found = new ArrayList<>();
        ownerJdbc.query("""
                SELECT c.table_name, c.column_name FROM information_schema.columns c
                  JOIN information_schema.columns t ON t.table_name = c.table_name AND t.table_schema = 'public' AND t.column_name = 'tenant_id'
                 WHERE c.table_schema = 'public' AND c.data_type IN ('text', 'character varying', 'jsonb', 'ARRAY')
                """, rs -> {
            String table = rs.getString(1), column = rs.getString(2);
            Long count = ownerJdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ? AND " + column + "::text ILIKE ?",
                    Long.class, tenant.id(), "%" + text + "%");
            if (count > 0) found.add(table + "." + column);
        });
        return found;
    }

    @Test
    void a_person_disappears_from_every_table_of_this_tenant_only() {
        TestTenant a = newTenant(), b = newTenant();
        Workspace wa = customers(a), wb = customers(b);
        String id = wa.object("Customer", ann()), inB = wb.object("Customer", ann());
        String joann = wa.object("Customer", Map.of("name", "Joann", "email", "joann@example.ch"));
        wa.api().patch("/api/v1/objects/" + id, Map.of("segment", "silver")).expect(200);
        wa.api().post("/api/v1/objects/" + joann + "/comments", Map.of("content", "same household as " + ANN)).expect(201);
        assertThat(tablesContaining(ANN, a)).contains("ontology_objects.properties", "object_history.properties", "property_lineage.new_value");
        List<String> before = tablesContaining(ANN, b);

        Map<String, Object> request = Map.of("identifiers", List.of(ANN), "reason", "request of 27 December");
        JsonNode preview = wa.api().post("/api/v1/privacy/erasure/preview", request).expect(200).json();
        assertThat(preview.path("executed").asBoolean()).isFalse();
        assertThat(preview.at("/objects/0/properties").valueStream().map(JsonNode::asString)).containsExactly("contacts", "email", "name", "phone");
        assertThat(preview.path("objects").size()).isEqualTo(1);
        assertThat(wa.get(id).at("/properties/email").asString()).isEqualTo(ANN);

        wa.api().post("/api/v1/privacy/erasure", request).expect(200);
        assertThat(tablesContaining(ANN, a)).containsExactlyInAnyOrder("ontology_objects.properties", "ontology_objects.blocking_keys",
                "object_history.properties", "property_lineage.new_value").as("only as part of joann@example.ch");
        assertThat(tablesContaining("Ann Muster", a)).isEmpty();
        assertThat(tablesContaining("123 45 67", a)).isEmpty();
        assertThat(wa.get(id).path("properties").toString())
                .isEqualTo("{\"name\":\"[erased]\",\"segment\":\"silver\",\"contacts\":{\"main\":{\"name\":\"Bob\"},\"backup\":{\"name\":\"[erased]\",\"email\":\"[erased]\"}}}");
        assertThat(wa.get(joann).at("/properties/email").asString()).isEqualTo("joann@example.ch");

        assertThat(tablesContaining(ANN, b)).isEqualTo(before);
        assertThat(wb.get(inB).at("/properties/name").asString()).isEqualTo("Ann Muster");
    }

    @Test
    void partial_matching_has_to_be_asked_for_and_escapes_wildcards() {
        Workspace w = customers(newTenant());
        w.object("Customer", Map.of("name", "Joann", "email", "joann@example.ch"));
        w.object("Customer", Map.of("name", "100% x_y"));
        assertThat(preview(w, "ann@example.ch", "EXACT")).isZero();
        assertThat(preview(w, "ann@example.ch", "PARTIAL")).isEqualTo(1);
        assertThat(preview(w, "0% x_", "PARTIAL")).isEqualTo(1);
        assertThat(preview(w, "%%%%%", "PARTIAL")).isZero();
        w.api().post("/api/v1/privacy/erasure", Map.of("identifiers", List.of("a@"))).expect(422);
    }

    private static int preview(Workspace w, String identifier, String mode) {
        return w.api().post("/api/v1/privacy/erasure/preview", Map.of("identifiers", List.of(identifier), "mode", mode))
                .expect(200).json().path("objects").size();
    }

    @Test
    void what_a_source_delivers_afterwards_is_ignored() {
        TestTenant tenant = newTenant();
        Workspace w = customers(tenant);
        TenantContext.runAs(tenant.id(), "system:sync", () -> {
            var records = List.of(new SourceRecord("1", mapper.valueToTree(ann())));
            var type = schema.type("Customer");
            var id = writer.upsertAll(type, null, records, null, true, ChangeSource.USER).ids().getFirst();
            w.api().post("/api/v1/privacy/erasure", Map.of("identifiers", List.of(ANN))).expect(200);
            assertThat(writer.upsertAll(type, null, records, null, true, ChangeSource.USER).unchanged()).isEqualTo(1);
            assertThat(w.get(id.toString()).at("/properties/name").asString()).isEqualTo("[erased]");
        });
    }

    @Test
    void users_erase_themselves_including_the_account() {
        TestTenant tenant = newTenant();
        Workspace w = customers(tenant);
        tenant.api().post("/api/v1/me/erase", Map.of("confirm", "DELETE MY DATA")).expect(409);   // the last owner
        Api member = newUser(tenant, Role.ADMIN);
        String email = member.get("/api/v1/me").json().at("/user/name").asString();
        String workflow = member.post("/api/v1/workflows", Map.of("name", "Mine", "steps", List.of(
                Map.of("type", "NOTIFY", "name", "tell", "recipients", List.of(email), "title", "x"), Map.of("type", "LOG", "message", "${trigger.who}")))).expect(201).json().path("id").asString();
        member.post("/api/v1/workflows/" + workflow + "/trigger", Map.of("who", email)).expect(202);
        eventually(() -> tenant.api().get("/api/v1/workflows/" + workflow + "/runs").json().at("/0/status").asString().equals("COMPLETED"));
        member.put("/api/v1/notifications/settings", Map.of("language", "de", "channels", List.of(Map.of("channel", "EMAIL")))).expect(200);
        member.upload("/api/v1/files", "x.csv", "a,b".getBytes()).expect(201);
        new Workspace(member).object("Customer", Map.of("name", "Me", "email", email));
        member.post("/api/v1/me/erase", Map.of("confirm", "yes")).expect(400);
        assertThat(member.get("/api/v1/me/erase/dry-run").expect(200).json().path("objects").size()).isEqualTo(1);
        member.post("/api/v1/me/erase", Map.of("confirm", "DELETE MY DATA")).expect(200);
        assertThat(tablesContaining(email, tenant)).isEmpty();
        JsonNode steps = tenant.api().get("/api/v1/workflows/" + workflow).expect(200).json().path("steps");
        assertThat(steps.at("/0/recipients/0").asString()).startsWith("erased-");
        assertThat(steps.at("/0/name").asString()).isEqualTo("tell");
        assertThat(w.search("Customer", "").path("totalCount").asInt()).isEqualTo(1);
    }

    /** As the application, with row level security: a condition on the table itself would read every row. */
    @Test
    void searches_use_the_indexes() {
        TestTenant tenant = newTenant();
        String type = customers(tenant).type("Other", "a:STRING");
        // Enough objects for an index to be worth it
        ownerJdbc.update("""
                INSERT INTO ontology_objects (tenant_id, object_type_id, properties, blocking_keys)
                SELECT ?, ?::uuid, jsonb_build_object('a', i::text), ARRAY['name:' || i] FROM generate_series(1, 20000) i""", tenant.id(), type);
        ownerJdbc.execute("ANALYZE ontology_objects");
        Map<String, String> searches = Map.of("idx_ontology_objects_properties", "SELECT system_objects_matching(CAST(ARRAY['$.** ? (@ == \"ann@example.ch\")'] AS jsonpath[]))",
                "idx_ontology_objects_properties_gin", "SELECT system_objects_containing('" + type + "', ARRAY['{\"a\": \"1\"}'::jsonb])",
                "idx_ontology_objects_blocking", "SELECT system_objects_sharing_key('" + type + "', ARRAY['name:77'], '" + type + "', 10)");
        searches.forEach((index, sql) -> TenantContext.runAs(tenant.id(), "test", () -> transaction.executeWithoutResult(status -> {
            String scans = "SELECT COALESCE(sum(pg_stat_get_xact_numscans(indexrelid)), 0) FROM pg_index WHERE indexrelid IN ('idx_ontology_objects_properties'::regclass, '" + index + "'::regclass)";
            long before = appJdbc.queryForObject(scans, Long.class);
            appJdbc.query(sql, rs -> { });
            assertThat(appJdbc.queryForObject(scans, Long.class)).as(index).isGreaterThan(before);
        })));
        ownerJdbc.update("DELETE FROM ontology_objects WHERE tenant_id = ?", tenant.id());
    }
}
