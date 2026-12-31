package com.nexoai.ontology.connector;

import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.support.Api;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** {@code POST /api/v1/objects/batch}, the way other systems deliver their data. */
class BatchIT extends ConnectorTest {

    private String edgar;

    @BeforeEach
    void schema() {
        String company = w.type("Company", "name:STRING*", "cik:STRING"), person = w.type("Person", "name:STRING*");
        tenant.api().post("/api/v1/ontology/link-types", Map.of("apiName", "is_officer_of", "displayName", "is officer of", "sourceObjectTypeId", person,
                "targetObjectTypeId", company, "cardinality", "MANY_TO_MANY", "properties", List.of(Map.of("apiName", "role", "displayName", "Role", "dataType", "STRING")))).expect(201);
        edgar = tenant.api().post("/api/v1/connectors", Map.of("apiName", "edgar", "connectorType", "PUSH")).expect(201).json().path("id").asString();
    }

    private static Map<String, Object> item(String type, String id, Map<String, ?> properties, List<?> links) {
        Map<String, Object> item = new HashMap<>(Map.of("objectType", type, "externalId", id, "links", links));
        if (properties != null) item.put("properties", properties);
        return item;
    }

    private static Map<String, Object> officer(String company, String role) {
        return Map.of("linkType", "is_officer_of", "targetType", "Company", "targetExternalId", company, "properties", Map.of("role", role));
    }

    private JsonNode send(Map<String, ?> more, Object... items) {
        Map<String, Object> body = new HashMap<>(Map.of("source", "edgar", "items", List.of(items)));
        body.putAll(more);
        return tenant.api().post("/api/v1/objects/batch", body).expect(200).json();
    }

    private static void assertCounts(JsonNode r, int created, int updated, int unchanged, int changedLinks, int waitingLinks, int rejected) {
        assertThat(List.of(r.path("created").asInt(), r.path("updated").asInt(), r.path("unchanged").asInt(), r.path("changedLinks").asInt(), r.path("waitingLinks").asInt(),
                r.path("rejected").asInt())).as(r.toString()).isEqualTo(List.of(created, updated, unchanged, changedLinks, waitingLinks, rejected));
    }

    private long rows(String table) {
        return ownerJdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Long.class, tenant.id());
    }

    private JsonNode officers() {
        JsonNode company = w.search("Company", "").at("/items/0");
        return tenant.api().graphql("query($id: ID!) { getObject(id: $id) { links(linkType: \"is_officer_of\", direction: INCOMING) { properties object { properties } } } }",
                Map.of("id", company.path("id").asString())).data("getObject").path("links");
    }

    @Test
    void one_object_by_the_id_it_has_elsewhere() {
        String path = "/api/v1/objects?objectType=Company&externalId=a%2F1&source=edgar";
        tenant.api().get(path).expect(404);
        String id = tenant.api().put(path, Map.of("name", "Alpha", "cik", "1")).expect(200).json().path("id").asString();
        JsonNode again = tenant.api().put(path, Map.of("name", "Alpha AG")).expect(200).json();
        assertThat(again.path("id").asString()).isEqualTo(id);
        assertThat(again.path("properties").toString()).as("the whole record").isEqualTo("{\"name\":\"Alpha AG\"}");
        assertThat(tenant.api().get(path).expect(200).json().path("id").asString()).isEqualTo(id);
        tenant.api().get("/api/v1/objects?objectType=Company&externalId=a%2F1").expect(404);   // another number range
        tenant.api().put("/api/v1/objects?objectType=Company&externalId=2&source=nobody", Map.of("name", "x")).expect(404);
        tenant.api().put(path, Map.of("cik", "1")).expect(422);
        assertThat(ownerJdbc.queryForObject("SELECT source_name FROM property_lineage WHERE object_id = ?::uuid AND new_value LIKE '%AG%'", String.class, id)).isEqualTo("edgar");
    }

    @Test
    void the_schema_can_be_taken_to_another_workspace() {
        JsonNode schema = tenant.api().get("/api/v1/ontology/schema").expect(200).json();
        TestTenant other = newTenant();
        assertThat(other.api().post("/api/v1/ontology/schema", schema.toString()).expect(200).json().path("created").size()).isEqualTo(3);
        assertThat(other.api().get("/api/v1/ontology/schema").expect(200).json()).isEqualTo(schema);
        newUser(tenant, Role.VIEWER).post("/api/v1/ontology/schema", schema.toString()).expect(403);
    }

    @Test
    void the_same_batch_twice_changes_nothing() {
        Object[] items = {item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c1", "CEO"))), item("Company", "c1", Map.of("name", "Alpha", "cik", "1"), List.of())};
        assertCounts(send(Map.of(), items), 2, 0, 0, 1, 0, 0);
        long history = rows("object_history"), lineage = rows("property_lineage"), audit = rows("audit_events");
        assertCounts(send(Map.of(), items), 0, 0, 2, 0, 0, 0);
        assertThat(List.of(rows("object_history"), rows("property_lineage"), rows("audit_events"))).isEqualTo(List.of(history, lineage, audit));
        assertThat(officers().at("/0/properties/role").asString()).isEqualTo("CEO");
        assertThat(ownerJdbc.queryForList("SELECT DISTINCT source_type || ' ' || source_name FROM property_lineage WHERE tenant_id = ?", String.class, tenant.id()))
                .containsExactly("CONNECTOR edgar");

        assertCounts(send(Map.of(), item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c1", "CFO")))), 0, 0, 1, 1, 0, 0);
        assertThat(officers().at("/0/properties/role").asString()).isEqualTo("CFO");
    }

    @Test
    void items_that_do_not_fit_are_reported_and_the_others_written() {
        JsonNode r = send(Map.of(), item("Company", "c1", Map.of("name", "Alpha"), List.of()), item("Company", "c2", Map.of("cik", "2"), List.of()),
                item("Nothing", "x", Map.of(), List.of()), item("Company", "", Map.of("name", "x"), List.of()),
                item("Person", "p1", Map.of("name", "Ann"), List.of(Map.of("linkType", "nope", "targetExternalId", "c1"))),
                item("Person", "p2", Map.of("name", "Ann"), List.of(Map.of("linkType", "is_officer_of", "targetExternalId", "c1", "properties", Map.of("role", 5)))),
                item("Company", "c3", Map.of("name", "x"), List.of(officer("c1", "CEO"))), item("Person", "p3", null, List.of(officer("c1", "CEO"))),
                item("Person", "p4", Map.of("name", "Bob"), List.of(officer("c1", "CTO"))));
        assertCounts(r, 2, 0, 0, 1, 0, 7);
        Map<Integer, String> reasons = new HashMap<>();
        r.path("rejections").forEach(x -> reasons.put(x.path("index").asInt(), x.at("/reasons/0/field").asString()));
        assertThat(reasons).isEqualTo(Map.of(1, "name", 2, "objectType", 3, "externalId", 4, "links[0]", 5, "links[0].role", 6, "links[0]", 7, "properties"));
    }

    @Test
    void a_link_waits_for_an_object_that_arrives_later() {
        assertCounts(send(Map.of(), item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c1", "CEO")))), 1, 0, 0, 0, 1, 0);
        send(Map.of(), item("Company", "c1", Map.of("name", "Alpha"), List.of()));
        assertThat(officers().at("/0/properties/role").asString()).isEqualTo("CEO");
    }

    @Test
    void links_are_added_or_replaced() {
        send(Map.of(), item("Company", "c1", Map.of("name", "Alpha"), List.of()), item("Company", "c2", Map.of("name", "Beta"), List.of()),
                item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c1", "CEO"))));
        send(Map.of(), item("Person", "p1", null, List.of(officer("c2", "Chair"))));
        assertThat(rows("object_links")).isEqualTo(2);
        send(Map.of("replaceLinks", true), item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c2", "Chair"))));
        assertThat(rows("object_links")).isEqualTo(1);
        send(Map.of(), Map.of("objectType", "Person", "externalId", "p1", "deleted", true));
        assertThat(count("Person")).isZero();
    }

    @Test
    void a_run_groups_requests_and_removes_what_is_gone() {
        String run = tenant.api().post("/api/v1/connectors/" + edgar + "/runs", null).expect(201).json().path("id").asString();
        send(Map.of("run", run), item("Company", "c1", Map.of("name", "Alpha"), List.of()), item("Person", "p1", Map.of("name", "Ann"), List.of()));
        send(Map.of("run", run), item("Company", "c2", Map.of("name", "Beta"), List.of()), item("Company", "c3", Map.of(), List.of()));
        JsonNode finished = tenant.api().post("/api/v1/connectors/" + edgar + "/runs/" + run + "/finish", Map.of("complete", true)).expect(200).json();
        assertRun(finished, "PARTIAL", 3, 0, 0, 0, 1);
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "run", run, "items", List.of())).expect(409);

        String second = tenant.api().post("/api/v1/connectors/" + edgar + "/runs", null).expect(201).json().path("id").asString();
        send(Map.of("run", second), item("Company", "c1", Map.of("name", "Alpha"), List.of()));
        assertRun(tenant.api().post("/api/v1/connectors/" + edgar + "/runs/" + second + "/finish", Map.of("complete", true)).expect(200).json(), "SUCCESS", 0, 0, 1, 2, 0);
        assertThat(count("Company") + count("Person")).isEqualTo(1);

        Api admin = newUser(tenant, Role.ADMIN);
        String third = tenant.api().post("/api/v1/connectors/" + edgar + "/runs", null).expect(201).json().path("id").asString();
        tenant.api().post("/api/v1/connectors/" + edgar + "/runs/" + third + "/finish", Map.of("error", "HTTP 500 from the source", "complete", true)).expect(200);
        eventually(() -> admin.get("/api/v1/notifications?unreadOnly=true").json().toString().contains("HTTP 500 from the source"));
        assertThat(count("Company")).isEqualTo(1);
    }

    @Test
    void sources_and_requests_are_checked() {
        w.type("Order", "no:STRING");
        String other = source("rest", "REST_API", "Order", Map.of("url", "http://localhost:1/x", "idField", "id"), Map.of());
        for (String name : List.of("rest", "nope")) {
            tenant.api().post("/api/v1/objects/batch", Map.of("source", name, "items", List.of())).expect(name.equals("rest") ? 409 : 404);
        }
        tenant.api().post("/api/v1/connectors/" + other + "/runs", null).expect(409);
        tenant.api().post("/api/v1/objects/batch", Map.of("run", UUID.randomUUID(), "items", List.of())).expect(422);
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar")).expect(422);
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 1_001; i++) many.add(item("Company", "c" + i, Map.of("name", "x"), List.of()));
        tenant.api().post("/api/v1/objects/batch", Map.of("items", many)).expect(422);
        newUser(tenant, Role.VIEWER).post("/api/v1/objects/batch", Map.of("items", List.of())).expect(403);
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "x", "connectorType", "CSV", "config", Map.of())).expect(422);

        // Ids belong to their source: without one, c1 is another object
        send(Map.of(), item("Company", "c1", Map.of("name", "Alpha"), List.of()));
        tenant.api().post("/api/v1/objects/batch", Map.of("items", List.of(item("Company", "c1", Map.of("name", "Alpha AG"), List.of())))).expect(200);
        assertThat(count("Company")).isEqualTo(2);
        TestTenant foreign = newTenant();
        foreign.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "items", List.of())).expect(404);
    }

    @Test
    void large_loads_are_streamed() throws Exception {
        ownerJdbc.update("UPDATE tenants SET max_objects = 1000000 WHERE id = ?", tenant.id());
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < 10_000; i++) {
            lines.append(i < 2_000 ? "{\"objectType\":\"Company\",\"externalId\":\"c" + i + "\",\"properties\":{\"name\":\"Company " + i + "\"}}"
                    : "{\"objectType\":\"Person\",\"externalId\":\"p" + i + "\",\"properties\":{\"name\":\"Person " + i + "\"},\"links\":[{\"linkType\":\"is_officer_of\",\"targetExternalId\":\"c"
                    + i % 2_000 + "\",\"properties\":{\"role\":\"CEO\"}}]}").append('\n');
        }
        long start = System.nanoTime();
        JsonNode r = mapper.readTree(stream(lines.toString(), 200));
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertCounts(r, 10_000, 0, 0, 8_000, 0, 0);
        assertThat(took).isLessThan(Duration.ofSeconds(60));
        System.out.println("10 000 objects with 8 000 links in " + took.toMillis() + " ms");

        String broken = stream("{\"objectType\":\"Company\",\"externalId\":\"z\",\"properties\":{\"name\":\"z\"}}\nno json\n", 400);
        assertThat(broken).contains("Line 2 is not valid");
        assertThat(stream("", 200)).contains("\"created\":0");
    }

    private String stream(String lines, int expected) throws IOException, InterruptedException {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(tenant.api().baseUrl() + "/api/v1/objects/batch?source=edgar"))
                .header("Authorization", "Bearer " + tenant.api().token()).header("Content-Type", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(lines)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return response.body();
    }

    /** The merge is played by a transaction that stops in the middle, so that both writers have looked up the object before it is gone. */
    @Test
    void what_arrives_during_a_merge_goes_to_the_object_that_remains() throws Exception {
        tenant.api().post("/api/v1/metrics", Map.of("apiName", "rating", "displayName", "Rating", "objectType", "Company")).expect(201);
        send(Map.of(), item("Company", "c1", Map.of("name", "Acme"), List.of()), item("Company", "c2", Map.of("name", "Globex"), List.of()));
        Function<String, UUID> id = name -> UUID.fromString(w.search("Company", "filter: [{property: \"name\", operator: EQUALS, value: \"" + name + "\"}]").at("/items/0/id").asString());
        UUID loser = id.apply("Acme"), winner = id.apply("Globex");
        CompletableFuture<Api.Response> value, officer;
        try (Connection merge = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); Statement sql = merge.createStatement()) {
            merge.setAutoCommit(false);
            sql.execute("SELECT 1 FROM ontology_objects WHERE id IN ('" + loser + "', '" + winner + "') ORDER BY id FOR UPDATE");
            value = CompletableFuture.supplyAsync(() -> tenant.api().post("/api/v1/observations/batch", Map.of("source", "edgar", "items",
                    List.of(Map.of("objectType", "Company", "externalId", "c1", "metric", "rating", "end", "2026-01-01", "value", 5)))));
            officer = CompletableFuture.supplyAsync(() -> tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "items",
                    List.of(item("Person", "p1", Map.of("name", "Ann"), List.of(officer("c1", "CEO")))))));
            eventually(() -> ownerJdbc.queryForObject("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted", Integer.class) >= 2);
            sql.execute("UPDATE ontology_objects SET deleted_at = now(), merged_into = '" + winner + "', merged_at = now() WHERE id = '" + loser + "'");
            merge.commit();
        }
        value.join().expect(200);
        officer.join().expect(200);
        assertThat(tenant.api().get("/api/v1/objects/" + winner + "/observations?metric=rating").expect(200).json().at("/values/0/value").asInt()).isEqualTo(5);
        assertThat(ownerJdbc.queryForList("SELECT target_id FROM object_links WHERE tenant_id = ?", UUID.class, tenant.id())).containsExactly(winner);
    }
}
