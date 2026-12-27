package com.nexoai.ontology.connector;

import com.nexoai.ontology.support.StubServer;
import com.nexoai.ontology.support.StubServer.Answer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class RestConnectorIT extends ConnectorTest {

    private StubServer api;

    @BeforeEach
    void start() {
        api = new StubServer();
        w.type("Customer", "name:STRING*", "email:STRING", "city:STRING", "revenue:DECIMAL", "since:DATE");
    }

    @AfterEach
    void stop() {
        api.close();
    }

    private static String customers(int from, int to) {
        return IntStream.range(from, to).mapToObj(i -> "{\"id\": " + i + ", \"name\": \"C" + i + "\"}").toList().toString();
    }

    @Test
    void values_arrive_exactly_and_with_the_mapping() {
        api.otherwise(200, """
                {"data": [{"id": 9007199254740993, "company": "Alpha", "address": {"city": "Bern"}, "turnover": 12345678901234567890.12,
                           "joined": "31.12.2024", "secret_note": "x", "email": null}]}""");
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/customers"), "dataPath", "$.data", "idField", "id"),
                Map.of("columnMapping", Map.of("company", "name", "address.city", "city", "turnover", "revenue",
                        "joined", Map.of("property", "since", "type", "DATE", "format", "dd.MM.yyyy"))));
        JsonNode run = sync(source);
        assertRun(run, "SUCCESS", 1, 0, 0, 0, 0);
        assertThat(run.path("ignoredColumns").toString()).isEqualTo("[\"secret_note\"]");
        JsonNode properties = w.search("Customer", "").at("/items/0/properties");
        assertThat(properties.toString()).contains("12345678901234567890.12").contains("\"2024-12-31\"").contains("Bern").doesNotContain("secret_note");
        assertThat(ownerJdbc.queryForObject("SELECT external_id FROM object_sources WHERE data_source_id = ?::uuid", String.class, source))
                .isEqualTo("9007199254740993");
        assertRun(sync(source), "SUCCESS", 0, 0, 1, 0, 0);
    }

    @Test
    void all_kinds_of_paging() {
        String all = "/items";
        api.answer(r -> {
            String path = r.path();
            Map<String, String> q = query(path);
            if (path.startsWith("/page")) {
                int page = Integer.parseInt(q.get("page"));
                return new Answer(200, customers((page - 1) * 40, Math.min(100, page * 40)), Map.of());
            }
            if (path.startsWith("/offset")) {
                int offset = Integer.parseInt(q.get("offset"));
                return new Answer(200, customers(offset, Math.min(100, offset + 40)), Map.of());
            }
            if (path.startsWith("/cursor")) {
                int from = q.containsKey("after") ? Integer.parseInt(q.get("after")) : 0;
                return new Answer(200, "{\"results\": " + customers(from, Math.min(100, from + 40)) + ", \"next\": " + (from + 40 < 100 ? "\"" + (from + 40) + "\"" : "null") + "}", Map.of());
            }
            int from = q.containsKey("from") ? Integer.parseInt(q.get("from")) : 0;
            return new Answer(200, customers(from, Math.min(100, from + 40)), from + 40 < 100
                    ? Map.of("Link", "</link?from=0>; rel=\"first\", </link?from=" + (from + 40) + ">; rel=\"next\"") : Map.of());
        });
        List<Map<String, Object>> configs = List.of(
                Map.of("url", api.url("/page"), "idField", "id", "pagination", Map.of("type", "PAGE", "param", "page", "sizeParam", "size", "size", 40)),
                Map.of("url", api.url("/offset"), "idField", "id", "pagination", Map.of("type", "OFFSET", "param", "offset")),
                Map.of("url", api.url("/cursor"), "idField", "id", "dataPath", "$.results[*]", "pagination", Map.of("type", "CURSOR", "param", "after", "cursorPath", "$.next")),
                Map.of("url", api.url("/link"), "idField", "id", "pagination", Map.of("type", "LINK_HEADER")));
        for (int i = 0; i < configs.size(); i++) {
            JsonNode run = sync(source("s" + i, "REST_API", "Customer", configs.get(i), Map.of()));
            assertThat(run.path("created").asInt()).as(configs.get(i) + " " + run).isEqualTo(100);
        }
    }

    private static Map<String, String> query(String path) {
        Map<String, String> parameters = new java.util.HashMap<>();
        if (path.contains("?")) for (String pair : path.substring(path.indexOf('?') + 1).split("&")) parameters.put(pair.split("=")[0], pair.split("=")[1]);
        return parameters;
    }

    @Test
    void incremental_loads_ask_for_changes_and_delete_nothing() {
        api.answer(r -> new Answer(200, r.path().contains("since=") ? "[{\"id\": 2, \"name\": \"Beta 2\", \"changed\": \"2026-02-01T00:00:00Z\"}]"
                : "[{\"id\": 1, \"name\": \"Alpha\", \"changed\": \"2026-01-05T00:00:00Z\"}, {\"id\": 2, \"name\": \"Beta\", \"changed\": \"2026-01-01T00:00:00Z\"}]", Map.of()));
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/c?active=true"), "idField", "id",
                "incremental", Map.of("param", "since", "field", "changed")), Map.of());
        assertRun(sync(source), "SUCCESS", 2, 0, 0, 0, 0);
        assertRun(sync(source), "SUCCESS", 0, 1, 0, 0, 0);
        assertThat(api.requests().getLast().path()).isEqualTo("/c?active=true&since=2026-01-05T00%3A00%3A00Z");
        assertThat(count("Customer")).isEqualTo(2);
        sync(source, Map.of("full", true));
        assertThat(api.requests().getLast().path()).isEqualTo("/c?active=true");
    }

    @Test
    void removed_records_are_deleted_but_a_broken_source_deletes_nothing() {
        api.otherwise(200, customers(0, 60));
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id"), Map.of());
        assertRun(sync(source), "SUCCESS", 60, 0, 0, 0, 0);
        api.otherwise(200, customers(0, 55));
        assertRun(sync(source), "SUCCESS", 0, 0, 55, 5, 0);
        api.otherwise(200, "[]");
        JsonNode suspicious = sync(source);
        assertRun(suspicious, "PARTIAL", 0, 0, 0, 0, 0);
        assertThat(suspicious.path("error").asString()).contains("55 of 55").contains("allowMassDelete");
        assertRun(sync(source, Map.of("allowMassDelete", true)), "SUCCESS", 0, 0, 0, 55, 0);
        assertThat(count("Customer")).isZero();

        api.otherwise(200, customers(0, 3));
        sync(source);
        tenant.api().patch("/api/v1/connectors/" + source, Map.of("deleteMissing", false)).expect(200);
        api.otherwise(200, customers(0, 1));
        assertRun(sync(source), "SUCCESS", 0, 0, 1, 0, 0);
        assertThat(count("Customer")).isEqualTo(3);
    }

    @Test
    void one_bad_record_costs_only_itself() {
        api.otherwise(200, "[{\"id\": 1, \"name\": \"A\"}, {\"id\": 2}, {\"name\": \"no id\"}, {\"id\": 3, \"name\": \"B\", \"revenue\": \"lots\"}, "
                + "{\"id\": 4, \"name\": \"C\", \"since\": \"2024-02-31\"}, {\"id\": 5, \"name\": \"D\\u0000\"}, {\"id\": 6, \"name\": \"E\"}]");
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id"), Map.of());
        assertRun(sync(source), "PARTIAL", 2, 0, 0, 0, 5);
        JsonNode rejected = tenant.api().get("/api/v1/connectors/" + source + "/rejected-records").expect(200).json();
        List<String> reasons = new ArrayList<>();
        rejected.forEach(r -> reasons.add(r.at("/reasons/0/field").asString() + ": " + r.at("/reasons/0/message").asString()));
        assertThat(reasons).hasSize(5).anyMatch(r -> r.contains("name: is required")).anyMatch(r -> r.contains("no id"))
                .anyMatch(r -> r.contains("revenue: has to be a number")).anyMatch(r -> r.startsWith("since:"));

        // A record that no longer fits is still there at the source, so its object stays
        api.otherwise(200, "[{\"id\": 1}, {\"id\": 6, \"name\": \"E\"}]");
        assertRun(sync(source), "PARTIAL", 0, 0, 1, 0, 1);
        assertThat(count("Customer")).isEqualTo(2);
    }

    @Test
    void failures_are_visible_and_slow_the_schedule_down() {
        api.otherwise(500, "{\"token\": \"leak\"}");
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id"), Map.of("syncIntervalCron", "0 * * * * *"));
        JsonNode run = sync(source);
        assertThat(run.path("status").asString()).isEqualTo("FAILED");
        assertThat(run.path("error").asString()).isEqualTo("The API answered with HTTP 500");
        sync(source);
        sync(source);
        JsonNode state = tenant.api().get("/api/v1/connectors/" + source).json();
        assertThat(state.path("consecutiveFailures").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(java.time.Instant.parse(state.path("nextRunAt").asString())).isAfter(java.time.Instant.now().plusSeconds(180));
        api.otherwise(200, "[]");
        sync(source);
        assertThat(tenant.api().get("/api/v1/connectors/" + source).json().path("consecutiveFailures").asInt()).isZero();
    }

    @Test
    void waits_when_the_api_is_overloaded() {
        api.answer(r -> api.requests().isEmpty() ? new Answer(429, "", Map.of("Retry-After", "1")) : new Answer(200, customers(0, 1), Map.of()));
        assertRun(sync(source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id"), Map.of())), "SUCCESS", 1, 0, 0, 0, 0);
        assertThat(api.requests()).hasSize(2);
    }

    @Test
    void credentials_do_not_follow_a_link_to_another_server() {
        try (StubServer thief = new StubServer()) {
            api.answer(r -> new Answer(200, customers(0, 1), Map.of("Link", "<" + thief.url("/x") + ">; rel=\"next\"")));
            JsonNode run = sync(source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id", "authToken", "tok-1",
                    "pagination", Map.of("type", "LINK_HEADER")), Map.of()));
            assertThat(run.path("error").asString()).contains("another server");
            assertThat(thief.requests()).isEmpty();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void secrets_are_encrypted_masked_and_kept(CapturedOutput log) {
        api.otherwise(200, customers(0, 1));
        var created = tenant.api().post("/api/v1/connectors", Map.of("apiName", "crm", "connectorType", "REST_API", "targetObjectType", "Customer",
                "config", Map.of("url", api.url("/c"), "idField", "id", "authToken", "TOP-SECRET-1", "headers", Map.of("X-Key", "TOP-SECRET-2", "Accept-Language", "de")))).expect(201);
        String source = created.json().path("id").asString(), path = "/api/v1/connectors/" + source;
        assertThat(created.json().at("/config/authToken").asString()).isEqualTo("********");
        assertThat(ownerJdbc.queryForObject("SELECT config::text FROM data_source_definitions WHERE id = ?::uuid", String.class, source))
                .doesNotContain("TOP-SECRET").contains("enc:v1:");
        sync(source);
        assertThat(api.requests().getLast().headers()).containsEntry("authorization", "Bearer TOP-SECRET-1").containsEntry("x-key", "TOP-SECRET-2");

        // As a form sends it back: masked, or without the secret
        tenant.api().patch(path, Map.of("config", Map.of("url", api.url("/c2"), "idField", "id", "headers", Map.of("X-Key", "********")))).expect(200);
        sync(source);
        assertThat(api.requests().getLast().path()).isEqualTo("/c2");
        assertThat(api.requests().getLast().headers()).containsEntry("authorization", "Bearer TOP-SECRET-1").containsEntry("x-key", "TOP-SECRET-2");
        // Whoever cannot read a secret must not send it elsewhere
        try (StubServer other = new StubServer()) {
            assertThat(tenant.api().patch(path, Map.of("config", Map.of("url", other.url("/c"), "idField", "id"))).expect(422).body()).contains("Enter the secrets again");
        }
        tenant.api().patch(path, Map.of("config", Map.of("url", api.url("/c"), "idField", "id", "authToken", "", "headers", Map.of()))).expect(200);
        sync(source);
        assertThat(api.requests().getLast().headers()).doesNotContainKeys("authorization", "x-key");

        for (String read : List.of(path, "/api/v1/connectors", path + "/runs", path + "/rejected-records", "/api/v1/audit")) {
            assertThat(tenant.api().get(read).expect(200).body()).doesNotContain("TOP-SECRET");
        }
        assertThat(log.getAll()).doesNotContain("TOP-SECRET");
    }

    @Test
    void wrong_configurations_are_refused_when_saving() {
        for (Map<String, ?> config : List.<Map<String, ?>>of(
                Map.of("url", api.url("/c")), Map.of("url", "file:///etc/passwd", "idField", "id"), Map.of("url", "http://127.0.0.1/", "idField", "id"),
                Map.of("url", "http://169.254.169.254/latest/meta-data", "idField", "id"),
                Map.of("url", api.url("/c"), "idField", "id", "dataPath", "$..x"),
                Map.of("url", api.url("/c"), "idField", "id", "pagination", Map.of("type", "SCROLL")))) {
            tenant.api().post("/api/v1/connectors", Map.of("apiName", "x", "connectorType", "REST_API", "targetObjectType", "Customer", "config", config)).expect(422);
        }
        Map<String, Object> good = new java.util.HashMap<>(Map.of("apiName", "x", "connectorType", "REST_API", "targetObjectType", "Customer",
                "config", Map.of("url", api.url("/c"), "idField", "id")));
        good.put("syncIntervalCron", "* * * * * *");
        tenant.api().post("/api/v1/connectors", good).expect(422);
        good.put("syncIntervalCron", "soon");
        tenant.api().post("/api/v1/connectors", good).expect(422);
        good.remove("syncIntervalCron");
        good.put("columnMapping", Map.of("a", "nowhere"));
        tenant.api().post("/api/v1/connectors", good).expect(422);
        good.put("columnMapping", Map.of("a", Map.of("property", "since", "type", "DATE", "format", "bogus")));
        tenant.api().post("/api/v1/connectors", good).expect(422);
        good.remove("columnMapping");
        String id = tenant.api().post("/api/v1/connectors", good).expect(201).json().path("id").asString();
        tenant.api().post("/api/v1/connectors", good).expect(409);
        JsonNode proposal = null;
        api.otherwise(200, "[{\"id\": 1, \"a\": {\"b\": \"2024-01-01\"}, \"n\": 1.5}, {\"id\": 2, \"n\": 3}]");
        proposal = tenant.api().post("/api/v1/connectors/inspect", Map.of("connectorType", "REST_API", "config", good.get("config"))).expect(200).json();
        assertThat(proposal.path("columns").toString()).contains("\"name\":\"a.b\",\"type\":\"DATE\",\"nullable\":true").contains("\"name\":\"n\",\"type\":\"DECIMAL\",\"nullable\":false");
        assertThat(tenant.api().post("/api/v1/connectors/" + id + "/test", null).expect(200).json().path("success").asBoolean()).isTrue();
        tenant.api().delete("/api/v1/connectors/" + id).expect(204);
        tenant.api().get("/api/v1/connectors/" + id).expect(404);
    }

    @Test
    void a_source_is_loaded_once_at_a_time() {
        api.answer(r -> {
            sleep(700);
            return new Answer(200, customers(0, 1), Map.of());
        });
        String source = source("crm", "REST_API", "Customer", Map.of("url", api.url("/c"), "idField", "id"), Map.of());
        String path = "/api/v1/connectors/" + source;
        tenant.api().post(path + "/sync", null).expect(202);
        tenant.api().post(path + "/sync", null).expect(409);
        com.nexoai.ontology.support.Workspace.eventually(() -> tenant.api().get(path).json().path("running").asBoolean());
        tenant.api().post(path + "/sync", null).expect(409);
        tenant.api().delete(path).expect(409);
        com.nexoai.ontology.support.Workspace.eventually(() -> !tenant.api().get(path).json().path("running").asBoolean());
        assertThat(tenant.api().get(path + "/runs").json().size()).isEqualTo(1);
        tenant.api().patch(path, Map.of("isActive", false)).expect(200);
        tenant.api().post(path + "/sync", null).expect(409);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
