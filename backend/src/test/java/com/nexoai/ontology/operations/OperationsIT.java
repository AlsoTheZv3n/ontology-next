package com.nexoai.ontology.operations;

import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class OperationsIT extends IntegrationTest {

    @Test
    void quality_scans_find_broken_rules_and_outdated_objects() {
        TestTenant tenant = newTenant();
        Workspace w = new Workspace(tenant.api());
        w.type("Customer", "name:STRING", "zip:STRING", "revenue:DECIMAL");
        w.object("Customer", Map.of("name", "Good", "zip", "3000"));
        String bad = w.object("Customer", Map.of("name", "Bad", "zip", "30"));
        String old = w.object("Customer", Map.of("name", "Old"));
        ownerJdbc.update("UPDATE ontology_objects SET properties = properties || '{\"revenue\": \"text\"}' WHERE id = ?::uuid", old);
        String path = "/api/v1/quality/Customer";
        String rule = tenant.api().post(path + "/rules", Map.of("propertyName", "zip", "ruleType", "REGEX", "value", "\\d{4}", "errorMessage", "is not a Swiss postcode")).expect(201).json().path("id").asString();
        tenant.api().post(path + "/rules", Map.of("propertyName", "zip", "ruleType", "REGEX", "value", "(", "errorMessage", "x")).expect(422);
        tenant.api().post(path + "/rules", Map.of("propertyName", "nope", "ruleType", "REQUIRED", "errorMessage", "x")).expect(422);
        tenant.api().get(path + "/report").expect(404);
        tenant.api().post(path + "/scan", null).expect(202);
        eventually(() -> tenant.api().get(path + "/report").json().path("status").asString().equals("COMPLETED"));
        JsonNode report = tenant.api().get(path + "/report").json();
        assertThat(report.path("totalObjects").asInt()).isEqualTo(3);
        assertThat(report.path("validObjects").asInt()).isEqualTo(1);
        assertThat(report.path("qualityScore").decimalValue()).isEqualByComparingTo("33.33");
        Map<String, String> issues = new HashMap<>();
        report.path("issues").forEach(i -> issues.put(i.path("objectId").asString(), i.at("/violations/0/field").asString()));
        assertThat(issues).isEqualTo(Map.of(bad, "zip", old, "revenue"));
        tenant.api().delete(path + "/rules/" + rule).expect(204);
        assertThat(tenant.api().get(path + "/rules").json().size()).isZero();
    }

    @Test
    void dashboards_searches_and_sums() {
        TestTenant tenant = newTenant();
        Workspace w = new Workspace(tenant.api());
        w.type("Sale", "region:STRING", "amount:DECIMAL");
        w.object("Sale", Map.of("region", "N", "amount", 0.1));
        w.object("Sale", Map.of("region", "N", "amount", 0.2));
        w.object("Sale", Map.of("region", "S", "amount", 5));
        JsonNode sums = tenant.api().post("/api/v1/reporting/aggregate", Map.of("objectType", "Sale", "operation", "SUM", "property", "amount", "groupBy", "region")).expect(200).json();
        assertThat(sums.at("/0/group").asString()).isEqualTo("N");
        assertThat(sums.at("/0/value").decimalValue()).isEqualByComparingTo("0.3");
        tenant.api().post("/api/v1/reporting/aggregate", Map.of("objectType", "Sale", "operation", "SUM", "property", "region")).expect(422);
        tenant.api().post("/api/v1/reporting/aggregate", Map.of("objectType", "Sale", "operation", "MEDIAN")).expect(400);

        String id = tenant.api().post("/api/v1/dashboards", Map.of("name", "Sales", "widgets", List.of(Map.of("type", "bar")))).expect(201).json().path("id").asString();
        assertThat(tenant.api().put("/api/v1/dashboards/" + id, Map.of("name", "Sales 2", "layout", Map.of("cols", 2))).expect(200).json().at("/layout/cols").asInt()).isEqualTo(2);
        assertThat(tenant.api().get("/api/v1/dashboards").json().size()).isEqualTo(1);
        tenant.api().delete("/api/v1/dashboards/" + id).expect(204);
        tenant.api().get("/api/v1/dashboards/" + id).expect(404);
        tenant.api().post("/api/v1/dashboards", Map.of()).expect(422);

        String search = tenant.api().post("/api/v1/saved-searches", Map.of("name", "North", "query", Map.of("objectType", "Sale"), "shared", true)).expect(201).json().path("id").asString();
        Api colleague = newUser(tenant, com.nexoai.ontology.core.security.Role.VIEWER);
        assertThat(colleague.get("/api/v1/saved-searches").json().size()).isEqualTo(1);
        colleague.delete("/api/v1/saved-searches/" + search).expect(404);
        tenant.api().delete("/api/v1/saved-searches/" + search).expect(204);
    }

    @Test
    void an_export_can_be_imported_elsewhere() throws Exception {
        TestTenant a = newTenant(), b = newTenant();
        Workspace w = new Workspace(a.api());
        String customer = w.type("Customer", "name:STRING*", "revenue:DECIMAL", "tier:ENUM(gold/silver)"), order = w.type("Order", "no:STRING#");
        w.linkType("placed", customer, order, "ONE_TO_MANY");
        w.linkType("knows", customer, customer, "MANY_TO_MANY");
        String c1 = w.object("Customer", Map.of("name", "Zoë\n1", "revenue", new java.math.BigDecimal("1234567890123456789.25"), "tier", "gold")), c2 = w.object("Customer", Map.of("name", "Two"));
        String gone = w.object("Customer", Map.of("name", "Deleted"));
        a.api().delete("/api/v1/objects/" + gone).expect(204);
        for (int i = 0; i < 3; i++) w.link("placed", c1, w.object("Order", Map.of("no", "o" + i)));
        w.link("knows", c1, c2);
        w.link("knows", c2, c1);
        a.api().patch("/api/v1/objects/" + c2, Map.of("revenue", 5)).expect(200);
        a.api().post("/api/v1/metrics", Map.of("apiName", "price", "displayName", "Price", "monetary", true)).expect(201);
        a.api().post("/api/v1/connectors", Map.of("apiName", "exchange", "connectorType", "PUSH")).expect(201);
        for (String value : List.of("10.50", "10.75")) {
            a.api().post("/api/v1/observations/batch", Map.of("source", "exchange", "items", List.of(Map.of("objectId", c1, "metric", "price", "end", "2025-01-31", "value",
                    new java.math.BigDecimal(value), "currency", "CHF")))).expect(200);
        }
        a.api().post("/api/v1/objects/" + c1 + "/comments", Map.of("content", "hello")).expect(201);

        JsonNode export = finished(a, a.api().post("/api/v1/data/exports", null).expect(202).json());
        assertThat(export.path("progress")).isEqualTo(mapper.readTree("{\"objects\":5,\"links\":5,\"observations\":2,\"history\":8,\"lineage\":14,\"comments\":1,\"actions\":0}"));
        JsonNode link = a.api().post("/api/v1/data/transfers/" + export.path("id").asString() + "/download-link", null).expect(200).json();
        String url = a.api().baseUrl() + link.path("url").asString();
        byte[] zip = download(url, 200);
        Map<String, String> files = unzip(zip);
        assertThat(files.keySet()).containsExactlyInAnyOrder("manifest.json", "schema.json", "objects.jsonl", "links.jsonl", "observations.jsonl", "history.jsonl", "lineage.jsonl", "comments.jsonl", "actions.jsonl");
        assertThat(files.get("objects.jsonl")).doesNotContain("Deleted").contains("1234567890123456789");
        download(url.substring(0, url.length() - 1) + (url.endsWith("0") ? "1" : "0"), 404);
        download(url.replace(a.id().toString(), b.id().toString()), 404);
        String expired = url.replaceAll("\\.(\\d{10})\\.", ".1000000000.");
        download(expired, 404);

        String file = b.api().upload("/api/v1/files", "export.zip", zip).expect(201).json().path("id").asString();
        JsonNode imported = finished(b, b.api().post("/api/v1/data/imports", Map.of("fileId", file)).expect(202).json());
        assertThat(imported.path("status").asString()).as(imported.toString()).isEqualTo("COMPLETED");
        assertThat(imported.path("progress")).isEqualTo(mapper.readTree("{\"schema\":5,\"objects\":5,\"links\":5,\"observations\":2}"));
        assertThat(contents(b)).isEqualTo(contents(a));
        long history = historyOf(b);
        JsonNode again = finished(b, b.api().post("/api/v1/data/imports", Map.of("fileId", file)).expect(202).json());
        assertThat(again.at("/progress/schema").asInt()).isZero();
        assertThat(contents(b)).isEqualTo(contents(a));
        assertThat(historyOf(b)).isEqualTo(history);

        String wrong = b.api().upload("/api/v1/files", "x.zip", "no zip".getBytes(StandardCharsets.UTF_8)).expect(201).json().path("id").asString();
        assertThat(finished(b, b.api().post("/api/v1/data/imports", Map.of("fileId", wrong)).expect(202).json()).path("error").asString()).contains("not an export");
    }

    private JsonNode finished(TestTenant tenant, JsonNode transfer) {
        String path = "/api/v1/data/transfers/" + transfer.path("id").asString();
        eventually(() -> List.of("COMPLETED", "FAILED").contains(tenant.api().get(path).json().path("status").asString()));
        return tenant.api().get(path).json();
    }

    private long historyOf(TestTenant tenant) {
        return ownerJdbc.queryForObject("SELECT count(*) FROM object_history WHERE tenant_id = ?", Long.class, tenant.id());
    }

    /** Objects, links and values over time without the ids, which differ between tenants. */
    private String contents(TestTenant tenant) {
        return ownerJdbc.queryForObject("""
                SELECT string_agg(line, E'\\n' ORDER BY line) FROM (
                    SELECT t.api_name || o.properties::text AS line FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id
                     WHERE o.tenant_id = ?1 AND o.deleted_at IS NULL
                    UNION ALL SELECT l.api_name || a.properties::text || b.properties::text FROM object_links k JOIN link_types l ON l.id = k.link_type_id
                      JOIN ontology_objects a ON a.id = k.source_id JOIN ontology_objects b ON b.id = k.target_id WHERE k.tenant_id = ?1
                    UNION ALL SELECT concat_ws(' ', m.api_name, d.api_name, o.properties->>'name', v.ends_at, v.value, v.currency, v.known_from, v.superseded_at)
                      FROM observations v JOIN metrics m ON m.id = v.metric_id JOIN ontology_objects o ON o.id = v.object_id JOIN data_source_definitions d ON d.id = v.data_source_id
                     WHERE v.tenant_id = ?1) x
                """.replace("?1", "'" + tenant.id() + "'"), String.class);
    }

    private static byte[] download(String url, int expected) throws Exception {
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(expected);
        return response.body();
    }

    private static Map<String, String> unzip(byte[] content) throws Exception {
        Map<String, String> files = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) files.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        }
        return files;
    }
}
