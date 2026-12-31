package com.nexoai.ontology.object;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class ResolutionIT extends IntegrationTest {

    private TestTenant tenant;
    private Workspace w;
    private String a, b, order;

    @BeforeEach
    void twoCustomersThatAreOne() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        String customer = w.type("Customer", "name:STRING", "email:STRING", "phone:STRING", "city:STRING");
        String orders = w.type("Order", "no:STRING");
        w.linkType("placed", customer, orders, "ONE_TO_MANY");
        a = w.object("Customer", Map.of("name", "Acme Corporation", "email", "info@acme.ch", "city", "Aarau"));
        b = w.object("Customer", Map.of("name", "ACME Corp", "email", "INFO@acme.ch", "phone", "+41 1"));
        w.object("Customer", Map.of("name", "Globex", "email", "hello@globex.com"));
        order = w.object("Order", Map.of("no", "1"));
        w.link("placed", b, order);
    }

    private JsonNode pending() {
        return w.api().get("/api/v1/resolution/pending").expect(200).json();
    }

    private String theOnlyPair() {
        eventually(() -> pending().size() > 0);
        JsonNode pairs = pending();
        assertThat(pairs.size()).isEqualTo(1);
        assertThat(pairs.at("/0/matchType").asString()).isEqualTo("EXACT");
        return pairs.at("/0/id").asString();
    }

    @Test
    void an_approved_pair_becomes_one_object_and_can_be_separated_again() {
        String pair = theOnlyPair();
        assertThat(w.api().post("/api/v1/resolution/" + pair + "/approve", null).expect(200).json().path("winnerId").asString()).isEqualTo(a);

        assertThat(w.get(a).path("properties")).isEqualTo(mapper.readTree(
                "{\"name\":\"Acme Corporation\",\"email\":\"info@acme.ch\",\"city\":\"Aarau\",\"phone\":\"+41 1\"}"));
        assertThat(w.get(b).path("id").asString()).as("the old id leads to the winner").isEqualTo(a);
        assertThat(w.search("Customer", "").path("totalCount").asInt()).isEqualTo(2);
        assertThat(customerOf(order)).isEqualTo(a);
        w.api().post("/api/v1/resolution/" + pair + "/approve", null).expect(409);

        w.api().post("/api/v1/resolution/" + pair + "/undo", null).expect(200);
        assertThat(w.get(b).at("/properties/name").asString()).isEqualTo("ACME Corp");
        assertThat(w.get(a).path("properties").has("phone")).isFalse();
        assertThat(customerOf(order)).isEqualTo(b);
        assertThat(pending().size()).isZero();
    }

    private String customerOf(String id) {
        return w.api().graphql("query($id: ID!) { getObject(id: $id) { linkedObjects(linkType: \"placed\", direction: INCOMING) { id } } }",
                Map.of("id", id)).data("getObject").at("/linkedObjects/0/id").asString();
    }

    @Test
    void a_rejected_pair_is_not_proposed_again() {
        String pair = theOnlyPair();
        w.api().post("/api/v1/resolution/" + pair + "/reject", null).expect(200);
        assertThat(w.api().post("/api/v1/resolution/scan?objectType=Customer", null).expect(202).json().path("objects").asInt()).isEqualTo(3);
        eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND type = 'RESOLVE'", Long.class, tenant.id()) == 0);
        assertThat(pending().size()).isZero();
        w.api().post("/api/v1/resolution/" + pair + "/approve", null).expect(409);
    }

    @Test
    void the_reviewer_can_choose_which_object_remains() {
        String pair = theOnlyPair();
        w.api().post("/api/v1/resolution/" + pair + "/approve?winner=" + order, null).expect(422);
        w.api().post("/api/v1/resolution/" + pair + "/approve?winner=" + b, null).expect(200);
        assertThat(w.get(a).path("id").asString()).isEqualTo(b);
        assertThat(w.get(b).at("/properties/city").asString()).isEqualTo("Aarau");
    }
}
