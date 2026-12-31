package com.nexoai.ontology.object;

import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Every way to change an object leaves the same traces. */
class ObjectWriteIT extends IntegrationTest {

    @Autowired
    ObjectWriter writer;
    @Autowired
    SchemaCatalog schema;
    @Autowired
    FieldVault vault;
    @Autowired
    TransactionTemplate transaction;

    private TestTenant tenant;
    private Workspace w;
    private String typeId;

    @BeforeEach
    void workspace() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        typeId = w.type("Customer", "name:STRING*", "email:STRING", "revenue:DECIMAL");
    }

    private void assertTraces(String id, String source) {
        JsonNode history = w.api().graphql("query($id: ID!) { getObjectHistory(objectId: $id) { operation version properties changeSource changedBy } }",
                Map.of("id", id)).data("getObjectHistory");
        assertThat(history.valueStream().map(h -> h.path("operation").asString())).containsExactly("DELETE", "UPDATE", "CREATE");
        assertThat(history.valueStream().map(h -> h.path("version").asInt())).containsExactly(3, 2, 1);
        assertThat(history.valueStream().map(h -> h.path("changeSource").asString())).containsOnly(source);
        assertThat(history.get(2).at("/properties/name").asString()).isEqualTo("Alpha");
        assertThat(history.get(1).at("/properties/name").asString()).isEqualTo("Beta");

        assertThat(ownerJdbc.queryForList("SELECT event_type FROM audit_events WHERE resource_id = ?::uuid ORDER BY created_at",
                String.class, id)).containsExactly("OBJECT_CREATED", "OBJECT_UPDATED", "OBJECT_DELETED");
        assertThat(ownerJdbc.queryForList("SELECT property_name || ':' || COALESCE(old_value, '-') || '>' || new_value FROM property_lineage"
                + " WHERE object_id = ?::uuid AND property_name = 'name' ORDER BY changed_at", String.class, id))
                .containsExactly("name:->Alpha", "name:Alpha>Beta");
        assertThat(ownerJdbc.queryForObject("SELECT sum(quantity) FROM usage_events WHERE tenant_id = ? AND event_type LIKE 'OBJECT_%'",
                Long.class, tenant.id())).isEqualTo(3);
        w.api().get("/api/v1/objects/" + id).expect(404);
    }

    @Test
    void graphql() {
        String id = w.api().graphql("mutation { createObject(objectType: \"Customer\", properties: {name: \"Alpha\"}) { id } }", Map.of())
                .data("createObject").path("id").asString();
        w.api().graphql("mutation($id: ID!) { updateObject(objectId: $id, properties: {name: \"Beta\"}) { version } }", Map.of("id", id)).data("updateObject");
        w.api().graphql("mutation($id: ID!) { deleteObject(objectId: $id) }", Map.of("id", id)).data("deleteObject");
        assertTraces(id, "USER");
    }

    @Test
    void rest() {
        String id = w.object("Customer", Map.of("name", "Alpha"));
        w.api().patch("/api/v1/objects/" + id, Map.of("name", "Beta")).expect(200);
        w.api().delete("/api/v1/objects/" + id).expect(204);
        assertTraces(id, "USER");
    }

    @Test
    void actions() {
        for (String operation : List.of("CREATE", "UPDATE", "DELETE")) {
            w.api().graphql("mutation { registerActionType(input: {apiName: \"" + operation + "\", displayName: \"x\", targetObjectType: \"Customer\", operation: "
                    + operation + "}) { id } }", Map.of()).data("registerActionType");
        }
        String execute = "mutation($a: String!, $id: ID, $p: JSON!) { executeAction(actionType: $a, objectId: $id, params: $p) { status objectId message } }";
        JsonNode created = w.api().graphql(execute, Map.of("a", "CREATE", "p", Map.of("name", "Alpha"))).data("executeAction");
        String id = created.path("objectId").asString();
        w.api().graphql(execute, Map.of("a", "UPDATE", "id", id, "p", Map.of("name", "Beta"))).data("executeAction");
        assertThat(w.api().graphql(execute, Map.of("a", "DELETE", "id", id, "p", Map.of())).data("executeAction").path("status").asString())
                .isEqualTo("EXECUTED");
        assertTraces(id, "ACTION");
    }

    @Test
    void n8n() {
        Api key = anonymous.withToken(w.api().post("/api/v1/api-keys", Map.of("name", "n8n", "scopes", List.of("objects:write")))
                .expect(201).json().path("secret").asString());
        String id = key.post("/api/v1/inbound/n8n/objects/Customer", Map.of("externalId", "7", "name", "Alpha")).expect(201).json().path("id").asString();
        assertThat(key.post("/api/v1/inbound/n8n/objects/Customer", Map.of("externalId", "7", "name", "Beta")).expect(200)
                .json().path("id").asString()).isEqualTo(id);
        assertThat(w.search("Customer", "").path("totalCount").asInt()).isEqualTo(1);
        w.api().delete("/api/v1/objects/" + id).expect(204);
        assertThat(ownerJdbc.queryForList("SELECT change_source FROM object_history WHERE object_id = ?::uuid ORDER BY object_version",
                String.class, id)).containsExactly("SYSTEM", "SYSTEM", "USER");
    }

    @Test
    void sources() {
        UUID source = UUID.randomUUID();
        ownerJdbc.update("INSERT INTO data_source_definitions (id, tenant_id, api_name, display_name, connector_type, config, is_active) VALUES (?, ?, 'crm', 'CRM', 'PUSH', '{}', false)",
                source, tenant.id());
        ChangeSource origin = ChangeSource.connector(source, "crm");
        String id = TenantContext.callAs(tenant.id(), "system:sync", () -> {
            var type = schema.type("Customer");
            UUID run = UUID.randomUUID();
            var first = writer.upsertAll(type, source, List.of(record("1", "Alpha")), run, true, origin);
            assertThat(writer.upsertAll(type, source, List.of(record("1", "Beta")), run, true, origin).updated()).isEqualTo(1);
            assertThat(writer.upsertAll(type, source, List.of(record("1", "Beta")), run, true, origin).unchanged()).isEqualTo(1);
            assertThat(writer.deleteMissing(source, type.id(), run, Instant.now().plusSeconds(60), 100, origin)).isZero();
            assertThat(writer.deleteMissing(source, type.id(), UUID.randomUUID(), Instant.now().plusSeconds(60), 100, origin)).isEqualTo(1);
            return first.ids().getFirst().toString();
        });
        assertTraces(id, "CONNECTOR");
    }

    private SourceRecord record(String id, String name) {
        return new SourceRecord(id, mapper.createObjectNode().put("name", name));
    }

    @Test
    void edits_survive_a_sync_until_the_source_changes_the_same_property() {
        TenantContext.runAs(tenant.id(), "x", () -> {
            var type = schema.type("Customer");
            var record = mapper.createObjectNode().put("name", "Alpha").put("email", "a@x.ch");
            UUID id = writer.upsertAll(type, null, List.of(new SourceRecord("1", record)), null, true, ChangeSource.USER).ids().getFirst();
            writer.update(id, mapper.createObjectNode().put("name", "Edited").put("email", "edited@x.ch"), null, ChangeSource.USER);
            writer.upsertAll(type, null, List.of(new SourceRecord("1", record.deepCopy().put("name", "Beta"))), null, true, ChangeSource.USER);
            assertThat(w.get(id.toString()).path("properties")).isEqualTo(mapper.createObjectNode().put("name", "Beta").put("email", "edited@x.ch"));
        });
    }

    @Test
    void a_batch_writes_what_fits_and_reports_the_rest() {
        Api api = w.api();
        w.type("Product", "sku:STRING#", "price:DECIMAL");
        JsonNode result = api.post("/api/v1/inbound/n8n/bulk/Product", List.of(
                Map.of("externalId", "1", "sku", "A", "price", 1.10), Map.of("externalId", "2", "sku", "B", "price", "cheap"),
                Map.of("externalId", "3", "sku", "A"), Map.of("sku", "C"), Map.of("externalId", "1", "sku", "D"),
                Map.of("externalId", "6", "sku", "E"))).expect(200).json();
        assertThat(result.path("created").asInt()).isEqualTo(2);
        assertThat(result.path("failed").valueStream().map(f -> f.path("index").asInt())).containsExactlyInAnyOrder(1, 2, 3, 4);
        assertThat(result.path("failed").toString()).contains("has to be a number", "already belongs", "is required", "more than once");
        assertThat(w.values(w.search("Product", ""), "sku")).containsExactlyInAnyOrder("A", "E");
    }

    @Test
    void outdated_versions_conflict() {
        String id = w.object("Customer", Map.of("name", "Alpha"));
        w.api().patch("/api/v1/objects/" + id + "?expectedVersion=1", Map.of("name", "Beta")).expect(200);
        w.api().patch("/api/v1/objects/" + id + "?expectedVersion=1", Map.of("name", "Gamma")).expect(409);
        w.api().delete("/api/v1/objects/" + id + "?expectedVersion=1").expect(409);
        var conflict = w.api().graphql("mutation($id: ID!) { updateObject(objectId: $id, properties: {}, expectedVersion: 1) { id } }", Map.of("id", id));
        assertThat(conflict.json().at("/errors/0/extensions/code").asString()).isEqualTo("CONFLICT");
        assertThat(w.get(id).at("/properties/name").asString()).isEqualTo("Beta");
    }

    @Test
    void concurrent_changes_are_all_applied() throws Exception {
        w.type("Counter", "a:STRING", "b:STRING", "c:STRING", "d:STRING", "e:STRING", "f:STRING");
        String id = w.object("Counter", Map.of());
        CountDownLatch done = new CountDownLatch(6);
        AtomicInteger failures = new AtomicInteger();
        for (String name : List.of("a", "b", "c", "d", "e", "f")) {
            Thread.ofVirtual().start(() -> {
                if (w.api().patch("/api/v1/objects/" + id, Map.of(name, "x")).status() != 200) failures.incrementAndGet();
                done.countDown();
            });
        }
        done.await();
        assertThat(failures).hasValue(0);
        assertThat(w.get(id).path("properties").size()).isEqualTo(6);
        assertThat(w.get(id).path("version").asInt()).isEqualTo(7);
    }

    @Test
    void invalid_objects_are_refused_with_every_reason() {
        Api.Response r = w.api().post("/api/v1/objects", Map.of("objectType", "Customer",
                "properties", Map.of("revenue", "much", "nickname", "x"))).expect(422);
        assertThat(r.json().path("errors").valueStream().map(e -> e.path("field").asString()))
                .containsExactlyInAnyOrder("revenue", "nickname", "name");
        w.api().post("/api/v1/objects", Map.of("objectType", "Nothing", "properties", Map.of())).expect(404);
        w.api().post("/api/v1/objects", Map.of("objectType", "Customer", "properties", List.of())).expect(422);
    }

    @Test
    void amounts_keep_every_digit() {
        String body = "{\"objectType\":\"Customer\",\"properties\":{\"name\":\"x\",\"revenue\":12345678901234567.8901234567890}}";
        String id = w.api().post("/api/v1/objects", body).expect(201).json().path("id").asString();
        assertThat(w.api().get("/api/v1/objects/" + id).body()).contains("12345678901234567.8901234567890");
        assertThat(w.api().graphql("mutation { createObject(objectType: \"Customer\", properties: {name: \"y\", revenue: 0.1234567890123456789}) { properties } }",
                Map.of()).body()).contains("0.1234567890123456789");
    }

    @Test
    void a_primary_key_exists_once() {
        w.type("Product", "sku:STRING#");
        String first = w.object("Product", Map.of("sku", "A"));
        w.api().post("/api/v1/objects", Map.of("objectType", "Product", "properties", Map.of("sku", "A"))).expect(409);
        String second = w.object("Product", Map.of("sku", "B"));
        w.api().patch("/api/v1/objects/" + second, Map.of("sku", "A")).expect(409);
        w.api().delete("/api/v1/objects/" + first).expect(204);
        w.api().patch("/api/v1/objects/" + second, Map.of("sku", "A")).expect(200);
    }

    @Test
    void unknown_properties_can_be_quarantined() {
        w.type("Loose", Map.of("unknownProperties", "QUARANTINE"), "a:STRING");
        String id = w.object("Loose", Map.of("a", "1", "b", 2));
        assertThat(w.get(id).path("properties").toString()).isEqualTo("{\"a\":\"1\"}");
        String stored = ownerJdbc.queryForObject("SELECT record::text FROM rejected_records WHERE object_id = ?::uuid", String.class, id);
        assertThat(stored).startsWith("{\"$sealed\"");
        assertThat(TenantContext.callAs(tenant.id(), "test", () -> vault.openDocument(stored)).toString()).isEqualTo("{\"b\":2}");
    }

    @Test
    void the_plan_limits_the_number_of_objects() {
        ownerJdbc.update("UPDATE tenants SET max_objects = 2 WHERE id = ?", tenant.id());
        w.object("Customer", Map.of("name", "1"));
        w.object("Customer", Map.of("name", "2"));
        Api.Response r = w.api().post("/api/v1/objects", Map.of("objectType", "Customer", "properties", Map.of("name", "3"))).expect(402);
        assertThat(r.json().path("code").asString()).isEqualTo("LIMIT_EXCEEDED");
    }

    @Test
    void nothing_remains_of_a_change_that_is_rolled_back() {
        TenantContext.runAs(tenant.id(), "x", () -> assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            writer.create("Customer", mapper.createObjectNode().put("name", "Ghost"), ChangeSource.USER);
            throw new IllegalStateException("later failure");
        })).hasMessage("later failure"));
        for (String table : List.of("ontology_objects", "object_history", "property_lineage", "jobs")) {
            assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, tenant.id())).isZero();
        }
    }

    @Test
    void earlier_states_can_be_read_and_compared() {
        String id = w.object("Customer", Map.of("name", "Alpha", "email", "a@x.ch"));
        String created = w.get(id).path("updatedAt").asString();
        Map<String, Object> change = new HashMap<>(Map.of("name", "Beta", "revenue", 5));
        change.put("email", null);
        w.api().patch("/api/v1/objects/" + id, change).expect(200);
        String changed = w.get(id).path("updatedAt").asString();
        Map<String, Object> times = Map.of("id", id, "from", created, "to", changed);
        JsonNode diff = w.api().graphql("query($id: ID!, $from: DateTime!, $to: DateTime!) { diffObject(objectId: $id, from: $from, to: $to) { added removed changed } }",
                times).data("diffObject");
        assertThat(diff.toString()).isEqualTo("{\"added\":{\"revenue\":5},\"removed\":{\"email\":\"a@x.ch\"},\"changed\":{\"name\":{\"before\":\"Alpha\",\"after\":\"Beta\"}}}");
        w.api().delete("/api/v1/objects/" + id).expect(204);
        String asOf = "query($id: ID!, $from: DateTime!) { getObjectAsOf(objectId: $id, asOf: $from) { properties } }";
        assertThat(w.api().graphql(asOf, Map.of("id", id, "from", created)).data("getObjectAsOf").at("/properties/name").asString()).isEqualTo("Alpha");
        assertThat(w.api().graphql(asOf, Map.of("id", id, "from", "2999-01-01T00:00:00Z")).data("getObjectAsOf").isNull()).isTrue();
    }
}
