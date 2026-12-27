package com.nexoai.ontology.object;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** Several sources describe the same companies and persons, with the template for finance. */
class MatchRulesIT extends IntegrationTest {

    /** Some of them sound alike and are not the same. */
    private static final String[] NAMES = {"Alpine Robotics", "Alpine Rail", "Alpina Robotic Arms", "Delta Air", "Delta Apparel", "Delta Dental", "Northern Trust", "Northern Oil",
            "United Steel", "United Stationers", "First Solar", "First Republic", "First Horizon", "General Mills", "General Motors", "General Dynamics", "American Water",
            "American Express", "American Tower", "Pacific Gas", "Pacific Biosciences", "Sun Life", "Sun Communities", "Sunrun", "Global Payments", "Globalstar", "Globe Life",
            "National Grid", "National Instruments", "National Beverage", "Union Pacific", "Union Bankshares", "Royal Gold", "Royal Caribbean", "Texas Roadhouse",
            "Texas Instruments", "Kellermann", "Kellerman", "Vector Group", "Victor Technologies", "Meridian Bio", "Meridian Bank", "Orion Energy", "Orion Marine",
            "Atlas Copper", "Atlas Air", "Summit Hotels", "Summit Materials", "Pioneer Foods", "Pioneer Power"};

    private TestTenant tenant;
    private Workspace w;

    @BeforeEach
    void finance() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        tenant.api().post("/api/v1/templates/finance/install", null).expect(200);
        int priority = 10;
        for (String source : List.of("edgar", "finnhub", "gleif")) {
            tenant.api().post("/api/v1/connectors", Map.of("apiName", source, "connectorType", "PUSH", "priority", priority += 10)).expect(201);
        }
    }

    private static Map<String, Object> item(String type, String id, Map<String, ?> properties, Object... links) {
        return Map.of("objectType", type, "externalId", id, "properties", properties, "links", List.of(links));
    }

    private void send(String source, List<?> items) {
        JsonNode r = tenant.api().post("/api/v1/objects/batch", Map.of("source", source, "items", items)).expect(200).json();
        assertThat(r.path("rejected").asInt()).as(r.toString()).isZero();
    }

    private void settled() {
        eventually(Duration.ofSeconds(60), () -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type IN ('RESOLVE', 'MATCH_RULES')", Long.class, tenant.id()) == 0);
    }

    private int count(String type) {
        return w.search(type, "").path("totalCount").asInt();
    }

    private JsonNode pending() {
        return tenant.api().get("/api/v1/resolution/pending?limit=200").expect(200).json();
    }

    private JsonNode company(String ticker) {
        return w.search("Company", "filter: [{property: \"ticker\", operator: EQUALS, value: \"" + ticker + "\"}]").path("items");
    }

    @Test
    void fifty_companies_from_three_sources_become_fifty_objects() {
        assertThat(NAMES).hasSize(50);
        List<Object> edgar = new ArrayList<>(), finnhub = new ArrayList<>(), gleif = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String cik = "%010d".formatted(1000 + i), isin = "US%09d0".formatted(i), lei = "LEI%017d".formatted(i), ticker = "T" + i, exchange = i % 2 == 0 ? "XNAS" : "XNYS";
            edgar.add(item("Company", cik, Map.of("name", NAMES[i].toUpperCase() + " INC", "cik", cik, "ticker", ticker, "exchange", exchange, "sicCode", "1000")));
            finnhub.add(item("Company", ticker, Map.of("name", NAMES[i] + ", Inc.", "ticker", ticker, "exchange", exchange, "isin", isin, "sector", "Industrials", "country", "US")));
            gleif.add(item("Company", lei, Map.of("name", NAMES[i] + " Incorporated", "lei", lei, "isin", isin, "country", "CA")));
        }
        send("gleif", gleif);
        send("edgar", edgar);
        send("finnhub", finnhub);
        settled();
        assertThat(count("Company")).isEqualTo(50);
        assertThat(pending().size()).isZero();
        for (int i = 0; i < 50; i++) {
            JsonNode found = company("T" + i);
            assertThat(found.size()).isEqualTo(1);
            JsonNode p = found.at("/0/properties");
            assertThat(p.path("name").asString()).as("the source with the lowest number wins").isEqualTo(NAMES[i].toUpperCase() + " INC");
            assertThat(p.path("country").asString()).isEqualTo("US");
            assertThat(List.of(p.path("cik").asString(), p.path("isin").asString(), p.path("lei").asString()))
                    .isEqualTo(List.of("%010d".formatted(1000 + i), "US%09d0".formatted(i), "LEI%017d".formatted(i)));
        }
        String id = company("T0").at("/0/id").asString();
        assertThat(tenant.api().get("/api/v1/lineage/" + id + "/name").expect(200).json().valueStream().map(e -> e.path("newValue").asString()))
                .contains("ALPINE ROBOTICS INC", "Alpine Robotics, Inc.", "Alpine Robotics Incorporated");

        // Loading again finds the merged objects, and a source that is believed less does not win
        send("gleif", gleif);
        send("finnhub", List.of(item("Company", "T0", Map.of("name", "Alpine Robotics Holding", "ticker", "T0", "exchange", "XNAS", "sector", "Robots"))));
        settled();
        assertThat(count("Company")).isEqualTo(50);
        JsonNode p = company("T0").at("/0/properties");
        assertThat(p.path("name").asString()).isEqualTo("ALPINE ROBOTICS INC");
        assertThat(p.path("sector").asString()).isEqualTo("Robots");
    }

    @Test
    void what_is_not_certain_waits_for_a_person() {
        send("edgar", List.of(item("Company", "1", Map.of("name", "Alpine Robotics Inc", "cik", "0000000001", "ticker", "ALP", "exchange", "XNAS")),
                item("Company", "2", Map.of("name", "Alpha Pharma Corp", "cik", "0000000002", "ticker", "ALP", "exchange", "XNAS")),   // took over the ticker
                item("Company", "3", Map.of("name", "Zurich Tools AG", "cik", "0000000003"))));
        send("finnhub", List.of(item("Company", "ZT", Map.of("name", "The Zurich Tools Holding", "country", "CH")), item("Company", "X", Map.of("name", "Zurich Insurance", "country", "CH"))));
        settled();
        assertThat(count("Company")).isEqualTo(5);
        Map<String, Double> pairs = new HashMap<>();
        pending().forEach(d -> pairs.put(d.path("matchType").asString() + " " + d.at("/features/field").asString(), d.path("confidence").asDouble()));
        assertThat(pairs).isEqualTo(Map.of("EXACT ticker + exchange", 0.8, "FUZZY name", 0.95));
    }

    private static Map<String, Object> office(String company, String source, String role) {
        return Map.of("linkType", "is_officer_of", "targetExternalId", company, "targetSource", source, "properties", Map.of("role", role));
    }

    /** Repeated, because the result must not depend on whether the persons or the companies are looked at first. */
    @RepeatedTest(5)
    void persons_are_the_same_only_at_the_same_company() {
        send("edgar", List.of(item("Company", "1", Map.of("name", "Alpine Robotics Inc", "cik", "0000000001", "ticker", "ALP", "exchange", "XNAS")),
                item("Company", "2", Map.of("name", "Delta Air Inc", "cik", "0000000002", "ticker", "DAL", "exchange", "XNYS")),
                item("Person", "p1", Map.of("name", "MEIER ANNA K"), office("1", "edgar", "CEO")), item("Person", "p2", Map.of("name", "MEIER ANNA"), office("2", "edgar", "CFO"))));
        send("finnhub", List.of(item("Person", "f1", Map.of("name", "Ms. Anna K. Meier"), office("ALP", "finnhub", "Chief Executive Officer"))));
        send("finnhub", List.of(item("Company", "ALP", Map.of("name", "Alpine Robotics", "ticker", "ALP", "exchange", "XNAS"))));
        settled();
        assertThat(count("Company")).isEqualTo(2);
        assertThat(count("Person")).isEqualTo(2);
        assertThat(pending().size()).isZero();
        JsonNode officers = tenant.api().graphql("query($id: ID!) { getObject(id: $id) { linkedObjects(linkType: \"is_officer_of\", direction: INCOMING) { properties } } }",
                Map.of("id", company("ALP").at("/0/id").asString())).data("getObject").path("linkedObjects");
        assertThat(officers.toString()).isEqualTo("[{\"properties\":{\"name\":\"MEIER ANNA K\"}}]");
    }

    @Test
    void a_wrong_merge_can_be_undone_and_is_not_repeated() {
        send("edgar", List.of(item("Company", "1", Map.of("name", "Alpine Robotics Inc", "ticker", "ALP", "exchange", "XNAS", "sicCode", "1"))));
        send("finnhub", List.of(item("Company", "ALP", Map.of("name", "Alpha Pharma", "ticker", "ALP", "exchange", "XNAS", "sector", "Health"))));
        settled();
        assertThat(count("Company")).isEqualTo(1);
        String decision = ownerJdbc.queryForObject("SELECT id::text FROM resolution_decisions WHERE tenant_id = ?", String.class, tenant.id());
        tenant.api().post("/api/v1/resolution/" + decision + "/undo", null).expect(200);
        assertThat(w.search("Company", "").path("items").valueStream().map(o -> o.path("properties").toString()).sorted())
                .isEqualTo(List.of("{\"name\":\"Alpha Pharma\",\"sector\":\"Health\",\"ticker\":\"ALP\",\"exchange\":\"XNAS\"}",
                        "{\"name\":\"Alpine Robotics Inc\",\"ticker\":\"ALP\",\"sicCode\":\"1\",\"exchange\":\"XNAS\"}"));
        tenant.api().post("/api/v1/resolution/scan?objectType=Company", null).expect(202);
        settled();
        assertThat(count("Company")).isEqualTo(2);
    }

    @Test
    void the_order_of_sources_can_differ_by_property_and_edits_stay() {
        String type = tenant.api().get("/api/v1/ontology/object-types").json().valueStream().filter(t -> t.path("apiName").asString().equals("Company")).findFirst().orElseThrow().path("id").asString();
        String path = "/api/v1/ontology/object-types/" + type + "/match-rules";
        String rules = tenant.api().get(path).expect(200).body();
        tenant.api().put(path, rules.replaceFirst("\\{", "{\"priority\": {\"name\": [\"finnhub\"]},")).expect(202);
        send("edgar", List.of(item("Company", "1", Map.of("name", "ALPINE ROBOTICS INC", "ticker", "ALP", "exchange", "XNAS", "country", "US", "sector", "A"))));
        settled();
        String id = company("ALP").at("/0/id").asString();
        tenant.api().patch("/api/v1/objects/" + id, Map.of("sector", "Entered by hand")).expect(200);
        send("finnhub", List.of(item("Company", "ALP", Map.of("name", "Alpine Robotics", "ticker", "ALP", "exchange", "XNAS", "country", "CH", "sector", "B"))));
        settled();
        JsonNode p = company("ALP").at("/0/properties");
        assertThat(List.of(p.path("name").asString(), p.path("country").asString(), p.path("sector").asString())).isEqualTo(List.of("Alpine Robotics", "US", "Entered by hand"));
        send("edgar", List.of(item("Company", "1", Map.of("name", "ALPINE ROBOTICS CORP", "ticker", "ALP", "exchange", "XNAS", "sector", "A"))));
        p = company("ALP").at("/0/properties");
        assertThat(p.path("name").asString()).isEqualTo("Alpine Robotics");
        assertThat(p.path("country").asString()).as("the next source steps in when the first one no longer has a value").isEqualTo("CH");

        for (String wrong : List.of("{\"keys\": [{\"properties\": []}]}", "{\"keys\": [{\"properties\": [\"nope\"]}]}", "{\"similarity\": {\"property\": \"name\", \"review\": 0.1}}",
                "{\"similarity\": {\"property\": \"name\", \"review\": 0.9, \"merge\": 0.8}}", "{\"similarity\": {\"property\": \"foundedYear\", \"review\": 0.9}}", "{\"priority\": {\"nope\": []}}")) {
            tenant.api().put(path, wrong).expect(422);
        }
        tenant.api().put(path, "{\"similarity\": {\"property\": \"name\", \"review\": 0.9, \"within\": \"measured_for\"}}").expect(422);
        tenant.api().delete(path).expect(202);
        tenant.api().get(path).expect(204);
    }
}
