package com.nexoai.ontology.object;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class ObjectSearchIT extends IntegrationTest {

    private Workspace w;

    @BeforeEach
    void companies() {
        w = new Workspace(newTenant().api());
        w.type("Company", "name:STRING*", "revenue:DECIMAL", "founded:DATE", "seen:DATETIME", "size:ENUM(SMALL/LARGE)",
                "listed:BOOLEAN", "tags:ARRAY", "staff:INTEGER");
        w.object("Company", Map.of("name", "Alpha", "revenue", 9, "founded", "1999-05-01", "seen", "2026-01-01T00:00:00+01:00",
                "size", "SMALL", "listed", true, "tags", List.of("bio", "ch"), "staff", 5));
        w.object("Company", Map.of("name", "beta 100%", "revenue", 100.5, "founded", "2010-01-01", "seen", "2026-01-01T00:00:00Z",
                "size", "LARGE", "listed", false, "tags", List.of("ch"), "staff", 50));
        w.object("Company", Map.of("name", "Gamma_x", "revenue", 20, "size", "LARGE"));
        w.object("Company", Map.of("name", "O'Neil \"Q\""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "name|EQUALS|\"Alpha\"|Alpha", "name|EQUALS|\"alpha\"|", "revenue|EQUALS|100.50|beta 100%", "listed|EQUALS|false|beta 100%",
            "name|EQUALS|\"O'Neil \\\"Q\\\"\"|O'Neil \"Q\"", "tags|EQUALS|[\"ch\"]|beta 100%",
            "size|NOT_EQUALS|\"LARGE\"|Alpha,O'Neil \"Q\"", "revenue|GREATER_THAN|9|beta 100%,Gamma_x", "revenue|GREATER_OR_EQUAL|100.5|beta 100%",
            "founded|GREATER_THAN|\"2000-01-01\"|beta 100%", "seen|LESS_THAN|\"2026-01-01T00:00:00Z\"|Alpha", "staff|LESS_OR_EQUAL|5|Alpha",
            "name|CONTAINS|\"ALPH\"|Alpha", "name|CONTAINS|\"0%\"|beta 100%", "name|CONTAINS|\"_\"|Gamma_x", "tags|CONTAINS|\"bio\"|Alpha",
            "name|IN|[\"Alpha\",\"Gamma_x\",\"none\"]|Alpha,Gamma_x", "revenue|IN|[9,20]|Alpha,Gamma_x", "name|IN|[]|",
            "revenue|IS_NULL|true|O'Neil \"Q\"", "founded|IS_NULL|false|Alpha,beta 100%", "size|EQUALS|\"HUGE\"|"})
    void operators_compare_by_type(String property, String operator, String value, String expected) {
        JsonNode page = w.search("Company", "filter: {property: \"" + property + "\", operator: " + operator + ", value: " + value + "}");
        assertThat(w.values(page, "name")).containsExactlyInAnyOrder(expected == null ? new String[0] : expected.split(","));
        assertThat(page.path("totalCount").asInt()).isEqualTo(page.path("items").size());
    }

    @Test
    void filters_can_be_combined_and_invalid_ones_are_refused() {
        assertThat(w.values(w.search("Company", "filter: [{property: \"size\", operator: EQUALS, value: \"LARGE\"},"
                + " {property: \"revenue\", operator: LESS_THAN, value: 50}]"), "name")).containsExactly("Gamma_x");
        for (String filter : List.of("{property: \"nope\", operator: EQUALS, value: 1}", "{property: \"revenue\", operator: EQUALS, value: \"much\"}",
                "{property: \"listed\", operator: GREATER_THAN, value: true}", "{property: \"revenue\", operator: CONTAINS, value: 1}",
                "{property: \"name\", operator: EQUALS, value: null}")) {
            var r = w.api().graphql("{ searchObjects(objectType: \"Company\", filter: " + filter + ") { totalCount } }", Map.of());
            assertThat(r.json().at("/errors/0/extensions/code").asString()).as(filter).isEqualTo("VALIDATION_FAILED");
        }
    }

    @Test
    void pages_follow_each_other_without_gaps_in_every_order() {
        w.type("Item", "n:INTEGER", "label:STRING");
        IntStream.range(0, 25).forEach(i -> w.object("Item", i % 5 == 0 ? Map.of("label", "x") : Map.of("n", i / 3, "label", "l" + i % 4)));
        for (String sort : List.of("", "sort: {property: \"n\"}, ", "sort: {property: \"n\", descending: true}, ", "sort: {property: \"label\"}, ")) {
            List<String> ids = new ArrayList<>(), keys = new ArrayList<>();
            String cursor = null;
            for (int page = 0; page < 3; page++) {
                JsonNode result = w.search("Item", sort + "pagination: {limit: 10" + (cursor == null ? "" : ", cursor: \"" + cursor + "\"") + "}");
                result.path("items").forEach(i -> {
                    ids.add(i.path("id").asString());
                    keys.add(i.at("/properties/n").asString(""));
                });
                assertThat(result.path("hasNextPage").asBoolean()).isEqualTo(page < 2);
                assertThat(result.path("totalCount").asInt()).isEqualTo(25);
                cursor = result.path("cursor").asString(null);
            }
            assertThat(cursor).isNull();
            assertThat(ids).hasSize(25).doesNotHaveDuplicates();
            if (sort.contains("\"n\"")) {
                List<Integer> numbers = keys.stream().filter(k -> !k.isEmpty()).map(Integer::valueOf).toList();
                assertThat(numbers).isSortedAccordingTo(sort.contains("true") ? (a, b) -> b - a : (a, b) -> a - b);
                assertThat(keys.subList(20, 25)).containsOnly("");   // missing values come last
            }
        }
        assertThat(w.search("Item", "pagination: {limit: 100000}").path("items").size()).isEqualTo(25);
        assertThat(w.api().graphql("{ searchObjects(objectType: \"Item\", pagination: {cursor: \"broken\"}) { cursor } }", Map.of()).hasGraphQlErrors()).isTrue();
    }

    @Test
    void aggregation_happens_over_all_objects() {
        String query = "{ sum: aggregateObjects(objectType: \"Company\", operation: SUM, property: \"revenue\") { value count }"
                + " groups: aggregateObjects(objectType: \"Company\", operation: MAX, property: \"revenue\", groupBy: \"size\","
                + " filter: {property: \"revenue\", operator: IS_NULL, value: false}) { group value count } }";
        JsonNode data = w.api().graphql(query, Map.of()).expect(200).json().path("data");
        assertThat(data.at("/sum/0/value").decimalValue()).isEqualByComparingTo("129.5");
        assertThat(data.path("groups").valueStream().map(g -> g.path("group").asString() + "=" + g.path("value").asDouble() + "/" + g.path("count").asInt()))
                .containsExactly("LARGE=100.5/2", "SMALL=9.0/1");
    }

    @Test
    void deleted_objects_are_gone_from_every_read_path() {
        String id = w.search("Company", "filter: {property: \"name\", operator: EQUALS, value: \"Alpha\"}").at("/items/0/id").asString();
        w.api().delete("/api/v1/objects/" + id).expect(204);
        assertThat(w.values(w.search("Company", ""), "name")).doesNotContain("Alpha").hasSize(3);
        assertThat(w.api().graphql("{ aggregateObjects(objectType: \"Company\", operation: COUNT) { value } }", Map.of())
                .data("aggregateObjects").at("/0/value").asInt()).isEqualTo(3);
        assertThat(w.api().graphql("query($id: ID!) { getObject(id: $id) { id } }", Map.of("id", id)).hasGraphQlErrors()).isTrue();
        assertThat(w.api().graphql("query($id: ID!) { loadObjectGraph(rootObjectId: $id) { nodes { id } } }", Map.of("id", id)).hasGraphQlErrors()).isTrue();
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM ontology_objects WHERE id = ?::uuid AND deleted_at IS NOT NULL", Long.class, id)).isEqualTo(1);
    }
}
