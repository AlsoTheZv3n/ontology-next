package com.nexoai.ontology.observation;

import com.nexoai.ontology.core.observation.ObservationStore;
import com.nexoai.ontology.core.security.Role;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Metrics and their values over time. */
class ObservationIT extends IntegrationTest {

    @Autowired
    ObservationStore store;

    private TestTenant tenant;
    private Workspace w;

    @BeforeEach
    void schema() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        w.type("Company", "name:STRING*");
        w.type("Person", "name:STRING*");
        metric(Map.of("apiName", "revenue", "displayName", "Revenue", "monetary", true, "objectType", "Company"));
        metric(Map.of("apiName", "price", "displayName", "Closing price", "monetary", true, "unit", "per share", "frequency", "DAILY"));
        metric(Map.of("apiName", "employees", "displayName", "Employees", "unit", "people"));
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "edgar", "connectorType", "PUSH", "priority", 10)).expect(201);
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "finnhub", "connectorType", "PUSH", "priority", 20)).expect(201);
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "edgar", "items", List.of(
                Map.of("objectType", "Company", "externalId", "c1", "properties", Map.of("name", "Alpha Energy")),
                Map.of("objectType", "Company", "externalId", "c2", "properties", Map.of("name", "Beta Foods"))))).expect(200);
    }

    private void metric(Map<String, ?> metric) {
        tenant.api().post("/api/v1/metrics", metric).expect(201);
    }

    private static Map<String, Object> value(String company, String metric, String start, String end, Object value, Object... more) {
        Map<String, Object> item = new HashMap<>(Map.of("objectType", "Company", "externalId", company, "objectSource", "edgar", "metric", metric, "end", end, "value", value));
        if (start != null) item.put("start", start);
        if (!metric.equals("employees")) item.put("currency", "USD");
        for (int i = 0; i < more.length; i += 2) item.put((String) more[i], more[i + 1]);
        return item;
    }

    private JsonNode send(String source, List<Map<String, Object>> items) {
        Map<String, Object> body = new HashMap<>(Map.of("items", items));
        if (source != null) body.put("source", source);
        return tenant.api().post("/api/v1/observations/batch", body).expect(200).json();
    }

    private static void assertCounts(JsonNode r, int created, int restated, int unchanged, int rejected) {
        assertThat(List.of(r.path("created").asInt(), r.path("restated").asInt(), r.path("unchanged").asInt(), r.path("rejected").asInt())).as(r.toString())
                .isEqualTo(List.of(created, restated, unchanged, rejected));
    }

    private String company(String name) {
        return w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"" + name + "\"}").at("/items/0/id").asString();
    }

    private JsonNode read(String object, String query) {
        return tenant.api().get("/api/v1/objects/" + object + "/observations?" + query).expect(200).json().path("values");
    }

    private static List<String> list(JsonNode values, String field) {
        return values.valueStream().map(v -> v.path(field).asString("")).toList();
    }

    @Test
    void values_are_found_by_range_frequency_and_count() {
        assertCounts(send("edgar", List.of(
                value("c1", "revenue", "2023-01-01", "2023-12-31", 100), value("c1", "revenue", "2024-01-01", "2024-12-31", 120.5),
                value("c1", "revenue", "2024-01-01", "2024-03-31", 28), value("c1", "revenue", "2024-04-01", "2024-06-30", 30),
                value("c1", "revenue", "2024-01-01", "2024-06-30", 58), value("c1", "price", null, "2024-06-28", 9.99),
                value("c2", "revenue", "2024-01-01", "2024-12-31", 7))), 7, 0, 0, 0);
        String alpha = company("Alpha Energy");
        assertThat(list(read(alpha, "metric=revenue&frequency=YEARLY"), "value")).containsExactly("100", "120.5");
        assertThat(list(read(alpha, "metric=revenue&frequency=QUARTERLY&from=2024-04-01&to=2024-06-30"), "value")).containsExactly("30");
        assertThat(list(read(alpha, "metric=revenue&latest=1"), "value")).containsExactly("120.5");
        assertThat(read(alpha, "metric=price").get(0).path("frequency").asString()).isEqualTo("DAILY");
        assertThat(read(alpha, "metric=price").get(0).path("unit").asString()).isEqualTo("per share");

        JsonNode page = tenant.api().graphql("""
                { searchObjects(objectType: "Company") { items { properties observations(metric: "revenue", range: {frequency: YEARLY, latest: 1}) { end value currency source } } }
                  getMetrics(objectType: "Person") { apiName } }""", Map.of()).expect(200).json();
        assertThat(page.has("errors")).as(page.toString()).isFalse();
        page.at("/data/searchObjects/items").forEach(o -> assertThat(o.at("/observations/0/value").asString())
                .isEqualTo(o.at("/properties/name").asString().startsWith("Alpha") ? "120.5" : "7"));
        assertThat(list(page.at("/data/getMetrics"), "apiName")).containsExactly("employees", "price");

        JsonNode overview = tenant.api().get("/api/v1/objects/" + alpha + "/metrics").expect(200).json();
        assertThat(overview.valueStream().map(m -> m.at("/metric/apiName").asString() + " " + m.path("count").asInt() + " " + m.at("/latest/value").asString()).toList())
                .containsExactly("price 1 9.99", "revenue 5 120.5");
    }

    @Test
    void a_restated_value_keeps_the_earlier_one() {
        send("edgar", List.of(value("c1", "revenue", "2023-01-01", "2023-12-31", 100, "publishedAt", "2024-02-10", "reference", "10-K 2023")));
        assertCounts(send("edgar", List.of(value("c1", "revenue", "2023-01-01", "2023-12-31", 100, "publishedAt", "2024-02-10"))), 0, 0, 1, 0);
        assertCounts(send("edgar", List.of(value("c1", "revenue", "2023-01-01", "2023-12-31", 97, "publishedAt", "2025-02-12", "reference", "10-K 2024"))), 0, 1, 0, 0);
        // An older publication that arrives late takes its place in the past
        assertCounts(send("edgar", List.of(value("c1", "revenue", "2023-01-01", "2023-12-31", 99, "publishedAt", "2024-01-20", "reference", "8-K"))), 0, 1, 0, 0);

        String alpha = company("Alpha Energy");
        assertThat(list(read(alpha, "metric=revenue"), "value")).containsExactly("97");
        assertThat(list(read(alpha, "metric=revenue&knownAt=2024-06-01"), "value")).containsExactly("100");
        assertThat(list(read(alpha, "metric=revenue&knownAt=2024-01-25"), "value")).containsExactly("99");
        assertThat(read(alpha, "metric=revenue&knownAt=2024-01-01")).isEmpty();
        JsonNode history = read(alpha, "metric=revenue&history=true");
        assertThat(list(history, "value")).containsExactly("99", "100", "97");
        assertThat(list(history, "supersededAt")).containsExactly("2024-02-10T00:00:00Z", "2025-02-12T00:00:00Z", "");
        assertThat(list(history, "reference")).containsExactly("8-K", "10-K 2023", "10-K 2024");
    }

    @Test
    void several_publications_of_a_period_in_one_batch_and_a_value_that_returns() {
        assertCounts(send("edgar", List.of(value("c1", "revenue", null, "2023-12-31", 3, "publishedAt", "2026-01-01"), value("c1", "revenue", null, "2023-12-31", 1, "publishedAt", "2024-01-01"),
                value("c1", "revenue", null, "2023-12-31", 2, "publishedAt", "2025-01-01"), value("c1", "revenue", null, "2023-12-31", 2, "publishedAt", "2025-06-01"))), 1, 2, 1, 0);
        assertCounts(send("edgar", List.of(value("c1", "revenue", null, "2023-12-31", 1, "publishedAt", "2026-02-01"))), 0, 1, 0, 0);
        assertThat(list(read(company("Alpha Energy"), "metric=revenue&history=true"), "value")).containsExactly("1", "2", "3", "1");
    }

    @Test
    void the_better_source_counts_and_a_person_overrules_both() {
        send("finnhub", List.of(value("c1", "price", null, "2024-06-28", 10), value("c1", "price", null, "2024-06-27", 8)));
        send("edgar", List.of(value("c1", "price", null, "2024-06-28", 11)));
        String alpha = company("Alpha Energy");
        assertThat(list(read(alpha, "metric=price"), "value")).containsExactly("8", "11");
        assertThat(list(read(alpha, "metric=price&source=finnhub"), "value")).containsExactly("8", "10");
        send(null, List.of(value("c1", "price", null, "2024-06-28", 12)));
        assertThat(list(read(alpha, "metric=price"), "value")).containsExactly("8", "12");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM audit_events WHERE tenant_id = ? AND event_type = 'OBSERVATIONS_WRITTEN'", Long.class, tenant.id())).isOne();
    }

    @Test
    void values_that_do_not_fit_are_reported() {
        String person = w.object("Person", Map.of("name", "Ann"));
        Map<String, Object> toPerson = new HashMap<>(Map.of("objectId", person, "metric", "revenue", "end", "2024-12-31", "value", 1, "currency", "USD"));
        JsonNode r = send("edgar", List.of(value("c1", "revenue", null, "2024-12-31", 1), value("c1", "turnover", null, "2024-12-31", 1),
                value("c9", "revenue", null, "2024-12-31", 1), value("c1", "revenue", null, "31.12.2024", 1), value("c1", "revenue", "2025-01-01", "2024-12-31", 1),
                value("c1", "revenue", null, "2024-12-31", 1, "currency", "Dollar"), value("c1", "employees", null, "2024-12-31", 5, "unit", "dogs"),
                value("c1", "employees", null, "2024-12-31", 5, "currency", "USD"), toPerson));
        assertCounts(r, 1, 0, 0, 8);
        assertThat(r.path("rejections").valueStream().map(x -> x.path("index").asInt() + " " + x.at("/reasons/0/field").asString()).toList())
                .containsExactly("1 metric", "2 externalId", "3 end", "4 start", "5 currency", "6 unit", "7 currency", "8 metric");
        tenant.api().get("/api/v1/objects/" + person + "/observations?metric=revenue&from=yesterday").expect(422);
        tenant.api().get("/api/v1/objects/" + person + "/observations?metric=turnover").expect(404);
    }

    @Test
    void a_merge_brings_the_values_together_and_can_be_undone() {
        String other = w.object("Company", Map.of("name", "Zeta Widgets"));
        send("edgar", List.of(value("c1", "price", null, "2024-06-27", 1), value("c1", "price", null, "2024-06-28", 2)));
        tenant.api().post("/api/v1/observations/batch", Map.of("items", List.of(Map.of("objectId", other, "metric", "price", "end", "2024-07-01", "value", 3, "currency", "USD")))).expect(200);
        String alpha = company("Alpha Energy");
        String type = ownerJdbc.queryForObject("SELECT object_type_id::text FROM ontology_objects WHERE id = ?::uuid", String.class, alpha);
        UUID decision = ownerJdbc.queryForObject("INSERT INTO resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type, confidence) VALUES (?, ?::uuid, ?::uuid, ?::uuid, 'FUZZY', 0.9) RETURNING id",
                UUID.class, tenant.id(), type, alpha, other);
        String winner = tenant.api().post("/api/v1/resolution/" + decision + "/approve?winner=" + alpha, null).expect(200).json().path("winnerId").asString(alpha);
        assertThat(list(read(winner, "metric=price"), "value")).containsExactly("1", "2", "3");
        assertThat(list(read(other, "metric=price"), "value")).as("the id of the merged object still works").containsExactly("1", "2", "3");
        tenant.api().post("/api/v1/resolution/" + decision + "/undo", null).expect(200);
        assertThat(list(read(alpha, "metric=price"), "value")).containsExactly("1", "2");
        assertThat(list(read(other, "metric=price"), "value")).containsExactly("3");
    }

    @Test
    void a_source_goes_on_after_its_object_was_merged_into_another_one() {
        tenant.api().post("/api/v1/objects/batch", Map.of("source", "finnhub", "items", List.of(
                Map.of("objectType", "Company", "externalId", "ALP", "properties", Map.of("name", "Zeta Widgets"))))).expect(200);
        List<Map<String, Object>> delivery = List.of(value("ALP", "price", null, "2024-06-27", 1, "objectSource", "finnhub"), value("ALP", "price", null, "2024-06-28", 2, "objectSource", "finnhub"));
        assertCounts(send("finnhub", delivery), 2, 0, 0, 0);
        String alpha = company("Alpha Energy"), other = company("Zeta Widgets");
        UUID decision = ownerJdbc.queryForObject("INSERT INTO resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type, confidence)"
                + " SELECT ?, object_type_id, id, ?::uuid, 'FUZZY', 0.9 FROM ontology_objects WHERE id = ?::uuid RETURNING id", UUID.class, tenant.id(), other, alpha);
        tenant.api().post("/api/v1/resolution/" + decision + "/approve?winner=" + alpha, null).expect(200);

        assertCounts(send("finnhub", delivery), 0, 0, 2, 0);
        assertCounts(send("finnhub", List.of(value("ALP", "price", null, "2024-06-28", 2.5, "objectSource", "finnhub"), value("ALP", "price", null, "2024-07-01", 3, "objectSource", "finnhub"))), 1, 1, 0, 0);
        assertThat(list(read(alpha, "metric=price"), "value")).containsExactly("1", "2.5", "3");

        tenant.api().post("/api/v1/resolution/" + decision + "/undo", null).expect(200);
        assertThat(read(alpha, "metric=price")).isEmpty();
        assertThat(list(read(other, "metric=price"), "value")).containsExactly("1", "2.5", "3");
    }

    @Test
    void permissions_and_other_tenants() {
        String alpha = company("Alpha Energy");
        send("edgar", List.of(value("c1", "price", null, "2024-06-28", 10)));
        var viewer = newUser(tenant, Role.VIEWER);
        viewer.get("/api/v1/objects/" + alpha + "/observations?metric=price").expect(200);
        viewer.post("/api/v1/observations/batch", Map.of("items", List.of())).expect(403);
        viewer.post("/api/v1/metrics", Map.of("apiName", "x", "displayName", "x")).expect(403);
        TestTenant stranger = newTenant();
        stranger.api().get("/api/v1/objects/" + alpha + "/observations?metric=price").expect(404);
        assertThat(stranger.api().get("/api/v1/metrics").expect(200).json()).isEmpty();
        tenant.api().delete("/api/v1/metrics/price").expect(409);
        tenant.api().delete("/api/v1/metrics/price?withValues=true").expect(204);
        tenant.api().get("/api/v1/objects/" + alpha + "/observations?metric=price").expect(404);
    }

    @Test
    void ten_years_of_a_series_among_a_million_values_take_less_than_100_ms() {
        // 400 companies with a price per day since 2017, about 2500 values each
        ownerJdbc.update("""
                INSERT INTO ontology_objects (id, tenant_id, object_type_id, properties)
                SELECT gen_random_uuid(), ?, t.id, jsonb_build_object('name', 'Load ' || i) FROM object_types t, generate_series(1, 400) i WHERE t.tenant_id = ? AND t.api_name = 'Company'
                """, tenant.id(), tenant.id());
        ownerJdbc.update("""
                INSERT INTO observations (tenant_id, object_id, origin_object_id, metric_id, ends_at, frequency, value, currency, known_from)
                SELECT o.tenant_id, o.id, o.id, m.id, d, 'DAILY', 100 + random(), 'USD', d FROM ontology_objects o JOIN metrics m ON m.tenant_id = o.tenant_id AND m.api_name = 'price',
                       generate_series(timestamptz '2017-01-01 00:00Z', timestamptz '2023-11-05 00:00Z', interval '1 day') d
                 WHERE o.tenant_id = ? AND o.properties->>'name' LIKE 'Load%'
                """, tenant.id());
        ownerJdbc.execute("ANALYZE observations");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM observations WHERE tenant_id = ?", Long.class, tenant.id())).isGreaterThanOrEqualTo(1_000_000);
        List<UUID> companies = ownerJdbc.queryForList("SELECT id FROM ontology_objects WHERE tenant_id = ? AND properties->>'name' LIKE 'Load%' ORDER BY id LIMIT 110", UUID.class, tenant.id());
        long[] nanos = TenantContext.callAs(tenant.id(), "test", () -> {
            UUID metric = ownerJdbc.queryForObject("SELECT id FROM metrics WHERE tenant_id = ? AND api_name = 'price'", UUID.class, tenant.id());
            return IntStream.range(0, 110).mapToLong(i -> {
                long start = System.nanoTime();
                var series = new ObservationStore.Series(companies.get(i), metric);
                var values = store.read(List.of(series), new ObservationStore.Range(java.time.Instant.parse("2014-01-01T00:00:00Z"), java.time.Instant.parse("2024-01-01T00:00:00Z"), null, null, null, null, false));
                assertThat(values.get(series)).hasSize(2500);
                return System.nanoTime() - start;
            }).skip(10).sorted().toArray();
        });
        System.out.printf("Series of 2500 among 1000000 values: median %.1f ms, p95 %.1f ms%n", nanos[50] / 1e6, nanos[95] / 1e6);
        assertThat(nanos[95]).as(Arrays.toString(nanos)).isLessThan(100_000_000L);
    }
}
