package com.nexoai.ontology.observation;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** Searching by the last values of metrics, comparing, and what is known about the sources. */
class ScreenerIT extends IntegrationTest {

    private static final int YEAR = LocalDate.now().getYear() - 1;

    private TestTenant tenant;
    private Workspace w;
    private String edgar;

    @BeforeEach
    void companies() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        w.type("Company", "name:STRING*", "sector:STRING");
        metric(Map.of("apiName", "revenue", "displayName", "Revenue", "monetary", true));
        metric(Map.of("apiName", "price", "displayName", "Price", "monetary", true, "frequency", "DAILY"));
        edgar = tenant.api().post("/api/v1/connectors", Map.of("apiName", "edgar", "displayName", "SEC EDGAR", "connectorType", "PUSH", "terms",
                Map.of("attribution", "Source: U.S. Securities and Exchange Commission", "url", "https://www.sec.gov/privacy", "expectedIntervalHours", 24))).expect(201).json().path("id").asString();
        company("a", "Alpha", "Energy", 100, 120, "USD");      // +20 %
        company("b", "Beta", "Energy", 500, 510, "USD");       // +2 %
        company("c", "Gamma", "Food", 50, 80, "USD");          // +60 %
        company("d", "Delta", "Food", 300, 270, "CHF");        // -10 %
        push(List.of(Map.of("objectType", "Company", "externalId", "e", "properties", Map.of("name", "Epsilon", "sector", "Food"))));
    }

    private void metric(Map<String, ?> metric) {
        tenant.api().post("/api/v1/metrics", metric).expect(201);
    }

    private void push(List<?> items) {
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "items", items)).expect(200);
    }

    private void company(String id, String name, String sector, int before, int after, String currency) {
        push(List.of(Map.of("objectType", "Company", "externalId", id, "properties", Map.of("name", name, "sector", sector))));
        List<Map<String, Object>> values = new ArrayList<>(List.of(revenue(id, YEAR - 1, before, currency), revenue(id, YEAR, after, currency)));
        Map<String, Object> quarter = new HashMap<>(revenue(id, YEAR, 1, currency));   // a quarter has to stay out of the comparison of years
        quarter.put("start", YEAR + "-10-01");
        values.add(quarter);
        tenant.api().post("/api/v1/observations/batch", Map.of("source", "edgar", "items", values)).expect(200);
    }

    private static Map<String, Object> revenue(String id, int year, int value, String currency) {
        return Map.of("objectType", "Company", "externalId", id, "metric", "revenue", "start", year + "-01-01", "end", year + "-12-31", "value", value, "currency", currency);
    }

    private JsonNode screen(Map<String, Object> request) {
        Map<String, Object> body = new HashMap<>(Map.of("objectType", "Company"));
        body.putAll(request);
        return tenant.api().post("/api/v1/screen", body).expect(200).json();
    }

    private static List<String> labels(JsonNode result) {
        return result.path("rows").valueStream().map(r -> r.path("label").asString()).toList();
    }

    private static final Map<String, Object> GROWTH = Map.of("metric", "revenue", "measure", "CHANGE"), REVENUE = Map.of("metric", "revenue");

    @Test
    void conditions_order_and_pages_are_applied_in_the_database() {
        JsonNode growing = screen(Map.of("conditions", List.of(Map.of("column", GROWTH, "operator", "GREATER_THAN", "value", 1)), "sortBy", GROWTH, "descending", true));
        assertThat(labels(growing)).containsExactly("Gamma", "Alpha", "Beta");
        JsonNode cell = growing.at("/rows/0/cells/0");
        assertThat(cell.path("value").asString() + " " + cell.path("base").asString() + " " + cell.path("unit").asString() + " " + cell.path("source").asString()).isEqualTo("60.00 50 % edgar");
        assertThat(cell.path("end").asString()).startsWith(YEAR + "-12-31");

        JsonNode energy = screen(Map.of("filters", List.of(Map.of("property", "sector", "operator", "EQUALS", "value", "Energy")), "columns", List.of(REVENUE), "descending", true));
        assertThat(labels(energy)).containsExactly("Beta", "Alpha");
        JsonNode first = screen(Map.of("columns", List.of(REVENUE), "limit", 2)), second = screen(Map.of("columns", List.of(REVENUE), "limit", 2, "offset", 2)),
                third = screen(Map.of("columns", List.of(REVENUE), "limit", 2, "offset", 4));
        assertThat(labels(first)).containsExactly("Gamma", "Alpha");
        assertThat(labels(second)).containsExactly("Delta", "Beta");
        assertThat(labels(third)).as("without a value last").containsExactly("Epsilon");
        assertThat(third.at("/rows/0/cells/0/value").isNull()).isTrue();
        assertThat(first.path("totalCount").asInt()).isEqualTo(5);
        assertThat(second.path("currencies").toString()).isEqualTo("[\"CHF\",\"USD\"]");
        assertThat(screen(Map.of("columns", List.of(Map.of("metric", "revenue", "frequency", "QUARTERLY")))).at("/rows/0/cells/0/value").asInt()).isOne();
        tenant.api().post("/api/v1/screen", Map.of("objectType", "Company", "columns", List.of(Map.of("metric", "nothing")))).expect(422);
        tenant.api().post("/api/v1/screen", Map.of("objectType", "Company", "conditions", List.of(Map.of("column", REVENUE, "operator", "CONTAINS", "value", 1)))).expect(422);
    }

    @Test
    void series_are_compared_without_mixing_quarters_and_years() {
        String alpha = w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Alpha\"}").at("/items/0/id").asString(),
                beta = w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Beta\"}").at("/items/0/id").asString();
        JsonNode compared = tenant.api().get("/api/v1/observations?objectId=" + alpha + "&objectId=" + beta + "&metric=revenue&metric=price&latest=5").expect(200).json();
        assertThat(compared.valueStream().map(c -> c.path("metric").asString() + c.path("values").valueStream().map(v -> v.path("value").asInt()).toList()).toList())
                .containsExactly("revenue[100, 120]", "revenue[500, 510]", "price[]", "price[]");
    }

    @Test
    void old_values_and_silent_sources_are_marked() {
        String alpha = w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Alpha\"}").at("/items/0/id").asString();
        tenant.api().post("/api/v1/observations/batch", Map.of("source", "edgar", "items", List.of(
                Map.of("objectId", alpha, "metric", "price", "end", LocalDate.now().minusDays(20).toString(), "value", 5, "currency", "USD")))).expect(200);
        JsonNode overview = tenant.api().get("/api/v1/objects/" + alpha + "/metrics").expect(200).json();
        assertThat(overview.valueStream().map(m -> m.at("/metric/apiName").asString() + " " + m.path("stale").asBoolean()).toList()).containsExactly("price true", "revenue false");
        JsonNode source = tenant.api().get("/api/v1/sources").expect(200).json().get(0);
        assertThat(source.path("overdue").asBoolean()).isFalse();
        assertThat(source.path("attribution").asString()).contains("Securities and Exchange Commission");

        ownerJdbc.update("UPDATE data_source_definitions SET last_synced_at = now() - interval '25 hours' WHERE id = ?::uuid", edgar);
        eventually(() -> notifications().contains("Nothing arrives from SEC EDGAR"));
        assertThat(tenant.api().get("/api/v1/sources").json().get(0).path("overdue").asBoolean()).isTrue();
        assertThat(tenant.api().get("/api/v1/objects/" + alpha + "/metrics").json().get(1).path("stale").asBoolean()).isTrue();
        tenant.api().post("/api/v1/observations/batch", Map.of("source", "edgar", "items", List.of(revenue("a", YEAR, 121, "USD")))).expect(200);
        assertThat(tenant.api().get("/api/v1/sources").json().get(0).path("overdue").asBoolean()).isFalse();
    }

    private List<String> notifications() {
        return ownerJdbc.queryForList("SELECT title FROM notifications WHERE tenant_id = ?", String.class, tenant.id());
    }

    @Test
    void a_source_can_be_switched_off_and_its_data_removed() {
        String other = tenant.api().post("/api/v1/connectors", Map.of("apiName", "crm", "connectorType", "PUSH")).expect(201).json().path("id").asString();
        String type = ownerJdbc.queryForObject("SELECT id::text FROM object_types WHERE tenant_id = ?", String.class, tenant.id());
        String alpha = w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Alpha\"}").at("/items/0/id").asString();
        // Alpha is known to the CRM as well, under another name and without a sector
        ownerJdbc.update("INSERT INTO object_sources (tenant_id, object_id, object_type_id, data_source_id, external_id, properties) VALUES (?, ?::uuid, ?::uuid, ?::uuid, 'x', '{\"name\": \"Alpha Ltd\"}')",
                tenant.id(), alpha, type, other);
        w.api().patch("/api/v1/objects/" + w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Beta\"}").at("/items/0/id").asString(), Map.of("sector", "Oil")).expect(200);

        tenant.api().delete("/api/v1/connectors/" + edgar + "/data").expect(409);
        tenant.api().patch("/api/v1/connectors/" + edgar, Map.of("isActive", false)).expect(200);
        tenant.api().delete("/api/v1/connectors/" + edgar).expect(409);
        tenant.api().delete("/api/v1/connectors/" + edgar + "/data").expect(202);
        eventually(() -> w.search("Company", "").path("totalCount").asInt() == 1);
        assertThat(w.get(alpha).path("properties").toString()).isEqualTo("{\"name\":\"Alpha Ltd\"}");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM observations WHERE tenant_id = ?", Long.class, tenant.id())).isZero();
        tenant.api().delete("/api/v1/connectors/" + edgar).expect(204);
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "items", List.of())).expect(404);
    }
}
