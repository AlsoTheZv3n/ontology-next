package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.access.AccessLog;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.Api;
import graphql.schema.GraphQLFieldDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.graphql.execution.GraphQlSource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Whoever reads data about people leaves a trace that cannot be changed unnoticed. */
class AccessLogIT extends HospitalTest {

    @Autowired
    RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired
    GraphQlSource graphQl;
    @Autowired
    AccessLog accessLog;

    private List<JsonNode> entries(String query) {
        return tenant.api().get("/api/v1/access-log?limit=500" + query).expect(200).json().valueStream().toList();
    }

    private long count() {
        return ownerJdbc.queryForObject("SELECT count(*) FROM access_log WHERE tenant_id = ?", Long.class, tenant.id());
    }

    /** What calls REST and GraphQL offer, taken from the application, so that a new one cannot be forgotten. */
    private Set<String> offered() {
        Set<String> offered = new TreeSet<>();
        requestMappingHandlerMapping.getHandlerMethods().forEach((mapping, method) -> {
            if (!method.getBeanType().getPackageName().startsWith("com.nexoai")) return;
            mapping.getMethodsCondition().getMethods().forEach(m -> mapping.getPathPatternsCondition().getPatternValues().forEach(p -> {
                if (m.name().equals("GET") || Set.of("/api/v1/screen", "/api/v1/reporting/aggregate", "/api/v1/cohorts/runs", "/api/v1/cohorts/members").contains(p)) offered.add(m + " " + p);
            }));
        });
        graphQl.schema().getQueryType().getFieldDefinitions().stream().map(GraphQLFieldDefinition::getName).forEach(f -> offered.add("query " + f));
        return offered;
    }

    @Test
    void every_way_to_read_objects_is_recorded() {
        Map<String, Function<Api, Api.Response>> reads = reads();

        // None of these returns data of objects
        Set<String> others = Set.of(
                "query getObjectType", "query getAllObjectTypes", "query getLinkTypes", "query getMetrics", "query getSchemaVersions", "query getActionTypes",   // schema
                "query extractProperties",   // looks at the text it is given
                "GET /api/v1/ontology/object-types", "GET /api/v1/ontology/object-types/{id}", "GET /api/v1/ontology/object-types/{id}/match-rules", "GET /api/v1/ontology/object-types/{id}/lifecycle",
                "GET /api/v1/ontology/link-types", "GET /api/v1/ontology/schema", "GET /api/v1/metrics", "GET /api/v1/templates", "GET /api/v1/sources", "GET /api/v1/connector-catalog",
                "GET /api/v1/connectors", "GET /api/v1/connectors/{id}", "GET /api/v1/connectors/{id}/runs", "GET /api/v1/connectors/{id}/runs/{runId}", "GET /api/v1/connectors/{id}/schema",   // numbers of records, not records
                "GET /api/v1/data/transfers", "GET /api/v1/data/transfers/{id}", "GET /api/v1/downloads/{token}", "GET /api/v1/files", "GET /api/v1/files/{id}");   // recorded when the link is made, see the next test
        Set<String> administration = new TreeSet<>(offered());
        administration.removeAll(reads.keySet());
        administration.removeAll(others);
        assertThat(administration).as("read data of objects through ObjectReader and test it here, or say above why there is none").allMatch(path ->
                path.matches("GET /api/(admin|auth|platform)/.*|GET /api/v1/(access-log.*|api-keys|audit.*|billing.*|cohorts.*|computed-properties|connections.*|connector.*|dashboards.*|data-profiles|embeddings/model|functions.*|invitations|jobs/dead|me.*|notifications.*"
                        + "|objects/\\{objectId}/watchers|privacy/keys|quality.*|saved-searches|settings.*|system.*|templates/\\{id}|tenant|users.*|workflows|workflows/\\{id})|GET .*oauth.*"));

        Set<String> silent = new TreeSet<>();
        reads.forEach((name, call) -> {
            long before = count();
            Api.Response answer = call.apply(tenant.api());
            assertThat(answer.status()).as(name + ": " + answer.body()).isBetween(200, 201);
            assertThat(answer.hasGraphQlErrors()).as(name + ": " + answer.body()).isFalse();
            if (count() == before) silent.add(name);
        });
        assertThat(silent).isEmpty();
        assertThat(entries("").toString()).doesNotContain(NAMES).doesNotContain(DIAGNOSES);
        assertThat(tenant.api().get("/api/v1/access-log/verification").expect(200).json().path("intact").asBoolean()).isTrue();
    }

    @Test
    void the_log_answers_who_saw_a_patient() {
        Api member = newUser(tenant, Role.MEMBER);
        String key = tenant.api().post("/api/v1/api-keys", Map.of("name", "lab", "scopes", List.of("objects:read"))).expect(201).json().path("secret").asString();
        String other = patient(9, south);
        member.get("/api/v1/objects/" + patient).expect(200);
        member.get("/api/v1/objects/" + other).expect(200);
        anonymous.withToken(key).graphql("{ searchObjects(objectType: \"Patient\", filter: {property: \"identifier\", operator: EQUALS, value: \"MRN-1\"}) { items { id } } }", Map.of()).data("searchObjects");
        member.graphql("{ aggregateObjects(objectType: \"Patient\", operation: COUNT) { value } }", Map.of()).data("aggregateObjects");
        member.get("/api/v1/objects/" + condition).expect(200);

        List<String> seen = entries("&objectId=" + patient).stream().map(e -> e.path("operation").asString() + " " + e.path("channel").asString() + " " + e.path("actor").asString().replaceAll("@.*|\\d", "")).toList();
        assertThat(seen).containsExactly("aggregate UI member", "search API_KEY apikey:lab", "object UI member", "create UI owner");
        assertThat(entries("&objectId=" + patient + "&related=true").stream().map(e -> e.path("operation").asString() + " " + e.path("objectTypes").get(0).asString()))
                .containsExactly("object Condition", "aggregate Patient", "search Patient", "object Patient", "create Condition", "create Patient");
        JsonNode search = entries("&objectId=" + patient).get(1);
        assertThat(search.path("detail").asString()).isEqualTo("identifier EQUALS");
        assertThat(search.path("resultCount").asInt()).isEqualTo(1);
        assertThat(search.path("classes").valueStream().map(JsonNode::asString)).containsExactlyInAnyOrder("CLINICAL", "IDENTIFYING");
        assertThat(entries("&channel=API_KEY")).hasSize(1);
        long last = entries("").getLast().path("seq").asLong();
        assertThat(entries("&before=" + (last + 1))).hasSize(1);

        member.get("/api/v1/access-log").expect(403);
        newUser(tenant, Role.ADMIN).get("/api/v1/access-log").expect(403);
        assertThat(newTenant().api().get("/api/v1/access-log?objectId=" + patient).expect(200).json().size()).isZero();
    }

    @Test
    void an_export_is_an_access_to_everybody() {
        String id = tenant.api().post("/api/v1/data/exports", Map.of("parts", List.of("OBJECTS"))).expect(202).json().path("id").asString();
        eventually(() -> tenant.api().get("/api/v1/data/transfers/" + id).json().path("status").asString().equals("COMPLETED"));
        tenant.api().post("/api/v1/data/transfers/" + id + "/download-link", null).expect(200);
        List<JsonNode> found = entries("&objectId=" + patient + "&channel=EXPORT");
        assertThat(found.stream().map(e -> e.path("operation").asString())).containsExactly("download", "export");
        assertThat(found.getLast().path("actor").asString()).isEqualTo(tenant.email());
        assertThat(found.getLast().path("resultCount").asInt()).isEqualTo(4);
    }

    @Test
    void data_that_is_not_about_people_leaves_no_entry() {
        w.type("Machine", "name:STRING");
        long before = count();
        w.get(w.object("Machine", Map.of("name", "Press")));
        w.search("Machine", "");
        assertThat(count()).isEqualTo(before);
    }

    @Test
    void a_changed_or_missing_entry_is_noticed() {
        for (int i = 0; i < 5; i++) w.get(patient);
        String path = "/api/v1/access-log/verification";
        assertThat(tenant.api().get(path).expect(200).json().path("intact").asBoolean()).isTrue();
        // The application itself cannot do it
        TenantContext.runAs(tenant.id(), "test", () -> {
            assertThatThrownBy(() -> appJdbc.update("UPDATE access_log SET actor = 'nobody'")).isInstanceOf(DataAccessException.class).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> appJdbc.update("DELETE FROM access_log")).isInstanceOf(DataAccessException.class).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> accessLog.trim(Instant.now())).hasMessageContaining("at least 30 days");
        });
        // Whoever controls the database can, but it shows
        ownerJdbc.update("UPDATE access_log SET actor = 'nobody' WHERE tenant_id = ? AND seq = 4", tenant.id());
        JsonNode broken = tenant.api().get(path).json();
        assertThat(broken.path("intact").asBoolean() + " " + broken.path("seq").asInt() + " " + broken.path("problem").asString()).isEqualTo("false 4 The entry was changed");
        ownerJdbc.update("UPDATE access_log SET actor = ? WHERE tenant_id = ? AND seq = 4", tenant.email(), tenant.id());
        assertThat(tenant.api().get(path).json().path("intact").asBoolean()).isTrue();
        ownerJdbc.update("DELETE FROM access_log WHERE tenant_id = ? AND seq = 5", tenant.id());
        assertThat(tenant.api().get(path).json().path("problem").asString()).isEqualTo("The entries 5 to 5 are missing");
    }

    @Test
    void old_entries_go_and_the_rest_still_holds_together() {
        for (int i = 0; i < 6; i++) w.get(patient);
        long all = count();
        ownerJdbc.update("UPDATE access_log SET at = now() - interval '5 years' WHERE tenant_id = ? AND seq <= 4", tenant.id());
        assertThat(TenantContext.<Long>callAs(tenant.id(), "test", () -> accessLog.trim(Instant.now().minus(Duration.ofDays(1095))))).isEqualTo(4);
        assertThat(count()).isEqualTo(all - 4);
        JsonNode v = tenant.api().get("/api/v1/access-log/verification").json();
        assertThat(v.path("intact").asBoolean()).as(v.toString()).isTrue();
        w.get(patient);
        assertThat(tenant.api().get("/api/v1/access-log/verification").json().path("lastSeq").asLong()).isEqualTo(all + 1);
    }

    @Test
    void readers_at_the_same_time_make_one_chain() throws Exception {
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 60; i++) threads.submit(() -> w.get(patient));
        }
        JsonNode v = tenant.api().get("/api/v1/access-log/verification").json();
        assertThat(v.path("intact").asBoolean()).as(v.toString()).isTrue();
        assertThat(v.path("entries").asInt()).isGreaterThanOrEqualTo(60);
        assertThat(new HashSet<>(ownerJdbc.queryForList("SELECT seq FROM access_log WHERE tenant_id = ?", Long.class, tenant.id()))).hasSize(v.path("entries").asInt());
    }

    @Test
    void a_million_entries_are_searched_by_patient_in_less_than_a_second() {
        ownerJdbc.update("""
                INSERT INTO access_log (tenant_id, seq, at, actor, channel, operation, object_types, object_ids, classes, result_count, key_version, previous, hash)
                SELECT ?, i, now() - i * interval '1 second', 'user' || i % 200, 'UI', 'search', '{Patient}', ARRAY[md5((i % 20000)::text)::uuid, md5((i % 7919 + 30000)::text)::uuid], '{IDENTIFYING}', 2, 1, '', ''
                  FROM generate_series(100, 1000099) i""", tenant.id());
        ownerJdbc.update("INSERT INTO access_log (tenant_id, seq, at, actor, channel, operation, object_types, object_ids, classes, result_count, key_version, previous, hash)"
                + " VALUES (?, 2000000, now(), 'rare', 'UI', 'object', '{Patient}', ARRAY[?::uuid], '{IDENTIFYING}', 1, 1, '', '')", tenant.id(), patient);
        ownerJdbc.execute("ANALYZE access_log");
        UUID frequent = ownerJdbc.queryForObject("SELECT md5('5')::uuid", UUID.class);
        for (String id : List.of(patient, frequent.toString())) {
            long[] millis = new long[20];
            for (int i = 0; i < millis.length; i++) {
                long start = System.nanoTime();
                assertThat(entries("&objectId=" + id)).isNotEmpty();
                millis[i] = (System.nanoTime() - start) / 1_000_000;
            }
            Arrays.sort(millis);
            System.out.printf("ACCESS LOG: a million entries by patient: median %d ms, p95 %d ms%n", millis[10], millis[18]);
            assertThat(millis[18]).isLessThan(1000);
        }
        ownerJdbc.update("DELETE FROM access_log WHERE tenant_id = ?", tenant.id());
    }
}
