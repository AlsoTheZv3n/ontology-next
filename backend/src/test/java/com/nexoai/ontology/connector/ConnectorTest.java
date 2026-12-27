package com.nexoai.ontology.connector;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** What tests of data sources share. */
abstract class ConnectorTest extends IntegrationTest {

    protected TestTenant tenant;
    protected Workspace w;

    @BeforeEach
    void tenant() {
        tenant = newTenant();
        ownerJdbc.update("UPDATE tenants SET max_connectors = 1000 WHERE id = ?", tenant.id());
        w = new Workspace(tenant.api());
    }

    protected String source(String name, String type, String objectType, Map<String, ?> config, Map<String, ?> more) {
        Map<String, Object> body = new HashMap<>(Map.of("apiName", name, "connectorType", type, "targetObjectType", objectType, "config", config));
        body.putAll(more);
        return tenant.api().post("/api/v1/connectors", body).expect(201).json().path("id").asString();
    }

    protected JsonNode sync(String source) {
        return sync(source, Map.of());
    }

    /** Loads the source and waits for the end. */
    protected JsonNode sync(String source, Map<String, ?> options) {
        String run = tenant.api().post("/api/v1/connectors/" + source + "/sync", options).expect(202).json().path("id").asString();
        String path = "/api/v1/connectors/" + source + "/runs/" + run;
        eventually(() -> !List.of("QUEUED", "RUNNING").contains(tenant.api().get(path).json().path("status").asString()));
        eventually(() -> !tenant.api().get("/api/v1/connectors/" + source).json().path("running").asBoolean());
        return tenant.api().get(path).expect(200).json();
    }

    protected static void assertRun(JsonNode run, String status, int created, int updated, int unchanged, int deleted, int rejected) {
        assertThat(List.of(run.path("status").asString(), run.path("created").asInt(), run.path("updated").asInt(), run.path("unchanged").asInt(),
                run.path("deleted").asInt(), run.path("rejected").asInt())).as(run.toString()).isEqualTo(List.of(status, created, updated, unchanged, deleted, rejected));
    }

    protected long count(String type) {
        return w.search(type, "").path("totalCount").asLong();
    }
}
