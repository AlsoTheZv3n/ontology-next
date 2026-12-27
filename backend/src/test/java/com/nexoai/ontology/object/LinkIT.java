package com.nexoai.ontology.object;

import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class LinkIT extends IntegrationTest {

    private Workspace w;
    private String customerType, orderType, customer, orderA, orderB;

    @BeforeEach
    void customerWithOrders() {
        w = new Workspace(newTenant().api());
        customerType = w.type("Customer", "name:STRING");
        orderType = w.type("Order", "no:STRING");
        w.linkType("placed", customerType, orderType, "ONE_TO_MANY");
        customer = w.object("Customer", Map.of("name", "Alpha"));
        orderA = w.object("Order", Map.of("no", "A"));
        orderB = w.object("Order", Map.of("no", "B"));
    }

    private Api.Response create(String type, String source, String target) {
        return w.api().post("/api/v1/links", Map.of("linkType", type, "sourceId", source, "targetId", target));
    }

    @Test
    void links_can_be_followed_in_both_directions() {
        w.link("placed", customer, orderA);
        w.api().graphql("mutation($s: ID!, $t: ID!) { createLink(linkType: \"placed\", sourceId: $s, targetId: $t) { id } }",
                Map.of("s", customer, "t", orderB)).data("createLink");

        JsonNode both = w.api().graphql("""
                query($c: ID!, $o: ID!) {
                    customer: getObject(id: $c) { linkedObjects(linkType: "placed") { properties } }
                    order: getObject(id: $o) { linkedObjects(linkType: "placed", direction: INCOMING) { properties
                        linkedObjects(linkType: "placed") { properties } } }
                    siblings: traverseLinks(objectId: $o, linkType: "placed", direction: BOTH, depth: 2) { properties }
                }""", Map.of("c", customer, "o", orderA)).expect(200).json().path("data");
        assertThat(both.at("/customer/linkedObjects").findValuesAsString("no")).containsExactly("A", "B");
        assertThat(both.at("/order/linkedObjects/0/properties/name").asString()).isEqualTo("Alpha");
        assertThat(both.at("/order/linkedObjects/0/linkedObjects").size()).isEqualTo(2);
        assertThat(both.path("siblings").size()).isEqualTo(2);
    }

    @Test
    void links_can_have_properties_of_their_own() {
        String type = w.api().post("/api/v1/ontology/link-types", Map.of("apiName", "knows", "displayName", "knows", "sourceObjectTypeId", customerType,
                "targetObjectTypeId", customerType, "cardinality", "MANY_TO_MANY", "properties", List.of(
                        Map.of("apiName", "since", "displayName", "Since", "dataType", "DATE", "isRequired", true),
                        Map.of("apiName", "share", "displayName", "Share", "dataType", "DECIMAL", "unit", "%")))).expect(201).json().path("id").asString();
        String beta = w.object("Customer", Map.of("name", "Beta"));
        Map<String, Object> link = new java.util.HashMap<>(Map.of("linkType", "knows", "sourceId", customer, "targetId", beta));
        w.api().post("/api/v1/links", link).expect(422);   // since is required
        link.put("properties", Map.of("since", "yesterday"));
        assertThat(w.api().post("/api/v1/links", link).expect(422).body()).contains("since");
        link.put("properties", Map.of("since", "2020-01-31", "share", 12.5));
        JsonNode created = w.api().post("/api/v1/links", link).expect(201).json();
        assertThat(created.at("/properties/since").asString()).isEqualTo("2020-01-31");
        String id = created.path("id").asString(), path = "/api/v1/links/" + id;

        link.put("properties", Map.of("share", 20));
        assertThat(w.api().post("/api/v1/links", link).expect(201).json().path("properties").toString()).isEqualTo("{\"share\":20,\"since\":\"2020-01-31\"}");
        w.api().patch(path, Map.of("other", 1)).expect(422);
        Map<String, Object> removal = new java.util.HashMap<>();
        removal.put("since", null);
        w.api().patch(path, removal).expect(422);
        w.api().patch(path, Map.of("share", 20)).expect(200);   // no change
        assertThat(ownerJdbc.queryForList("SELECT event_type FROM audit_events WHERE resource_id = ?::uuid ORDER BY created_at", String.class, id))
                .containsExactly("LINK_CREATED", "LINK_UPDATED");

        w.api().post("/api/v1/ontology/link-types/" + type + "/properties", Map.of("apiName", "note", "displayName", "Note", "dataType", "STRING")).expect(201);
        w.api().post("/api/v1/ontology/link-types/" + type + "/properties", Map.of("apiName", "note", "displayName", "Note", "dataType", "STRING")).expect(409);
        w.api().post("/api/v1/ontology/link-types/" + type + "/properties", Map.of("apiName", "x", "displayName", "x", "dataType", "STRING", "isRequired", true)).expect(422);
        w.api().patch(path, Map.of("note", "met in Bern")).expect(200);
        JsonNode read = w.api().graphql("""
                query($id: ID!) {
                    getObject(id: $id) { links(linkType: "knows") { id properties object { properties } } }
                    loadObjectGraph(rootObjectId: $id) { edges { properties } }
                    getLinkTypes(sourceObjectType: "Customer") { apiName properties { apiName unit } }
                }""", Map.of("id", customer)).expect(200).json().path("data");
        assertThat(read.at("/getObject/links/0/id").asString()).isEqualTo(id);
        assertThat(read.at("/getObject/links/0/object/properties/name").asString()).isEqualTo("Beta");
        assertThat(read.at("/loadObjectGraph/edges/0/properties/note").asString()).isEqualTo("met in Bern");
        assertThat(read.path("getLinkTypes").toString()).contains("{\"apiName\":\"share\",\"unit\":\"%\"}");
    }

    @Test
    void creating_a_link_twice_changes_nothing() {
        String first = w.link("placed", customer, orderA);
        assertThat(w.link("placed", customer, orderA)).isEqualTo(first);
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM audit_events WHERE resource_id = ?::uuid", Long.class, first)).isEqualTo(1);
    }

    @Test
    void types_and_cardinality_are_enforced() {
        w.link("placed", customer, orderA);
        String other = w.object("Customer", Map.of("name", "Beta"));
        create("placed", other, orderA).expect(409);          // an order has one customer
        create("placed", orderA, customer).expect(422);
        create("nothing", customer, orderA).expect(404);
        create("placed", customer, UUID.randomUUID().toString()).expect(404);
        w.linkType("main", customerType, orderType, "ONE_TO_ONE");
        w.link("main", customer, orderA);
        create("main", customer, orderB).expect(409);
        w.linkType("related", orderType, orderType, "MANY_TO_MANY");
        w.link("related", orderA, orderB);
        w.link("related", orderB, orderA);
    }

    @Test
    void link_changes_are_audited_and_appear_in_the_lineage_of_the_source() {
        String id = w.link("placed", customer, orderA);
        w.api().delete("/api/v1/links/" + id).expect(204);
        w.api().delete("/api/v1/links/" + id).expect(404);
        assertThat(ownerJdbc.queryForList("SELECT event_type FROM audit_events WHERE resource_id = ?::uuid ORDER BY created_at",
                String.class, id)).containsExactly("LINK_CREATED", "LINK_DELETED");
        assertThat(ownerJdbc.queryForList("SELECT COALESCE(old_value, '-') || '>' || COALESCE(new_value, '-') FROM property_lineage"
                + " WHERE object_id = ?::uuid AND property_name = 'link:placed' ORDER BY changed_at", String.class, customer))
                .containsExactly("->" + orderA, orderA + ">-");
    }

    @Test
    void deleting_an_object_removes_its_links() {
        w.link("placed", customer, orderA);
        w.api().delete("/api/v1/objects/" + orderA).expect(204);
        assertThat(w.api().graphql("query($c: ID!) { getObject(id: $c) { linkedObjects(linkType: \"placed\") { id } } }",
                Map.of("c", customer)).data("getObject").path("linkedObjects").size()).isZero();
    }

    @Test
    void graphs_and_paths() {
        w.link("placed", customer, orderA);
        w.linkType("related", orderType, orderType, "MANY_TO_MANY");
        w.link("related", orderA, orderB);
        w.link("related", orderB, orderA);   // a cycle must not matter
        JsonNode graph = w.api().graphql("query($c: ID!) { loadObjectGraph(rootObjectId: $c, depth: 9) { nodes { id depth label } edges { linkType } truncated } }",
                Map.of("c", customer)).data("loadObjectGraph");
        assertThat(graph.path("nodes").valueStream().map(n -> n.path("depth").asInt())).containsExactly(0, 1, 2);
        assertThat(graph.path("edges").size()).isEqualTo(3);
        String path = "query($a: ID!, $b: ID!, $n: Int) { findPath(fromObjectId: $a, toObjectId: $b, maxHops: $n) { id } }";
        assertThat(w.api().graphql(path, Map.of("a", customer, "b", orderB, "n", 3)).data("findPath").findValuesAsString("id"))
                .containsExactly(customer, orderA, orderB);
        assertThat(w.api().graphql(path, Map.of("a", customer, "b", orderB, "n", 1)).data("findPath").size()).isZero();
    }

    @Test
    void every_object_of_a_page_gets_its_own_links() {
        List<String> customers = java.util.stream.IntStream.range(0, 20).mapToObj(i -> w.object("Customer", Map.of("name", "c" + i))).toList();
        customers.forEach(c -> w.link("placed", c, w.object("Order", Map.of("no", "o"))));
        JsonNode items = w.api().graphql("{ searchObjects(objectType: \"Customer\", pagination: {limit: 50}) { items { linkedObjects(linkType: \"placed\") { id } } } }",
                Map.of()).data("searchObjects").path("items");
        assertThat(items.valueStream().mapToInt(i -> i.path("linkedObjects").size()).sum()).isEqualTo(20);
    }

    @Test
    void queries_have_a_depth_limit() {
        String nested = "id";
        for (int i = 0; i < 16; i++) nested = "linkedObjects(linkType: \"placed\") { " + nested + " }";
        assertThat(w.api().graphql("query($c: ID!) { getObject(id: $c) { " + nested + " } }", Map.of("c", customer)).body())
                .contains("maximum query depth exceeded");
    }
}
