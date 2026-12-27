package com.nexoai.ontology.object;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs with the hash embedding unless NEXO_TEST_MODEL_PATH points to the real model. */
class EmbeddingIT extends IntegrationTest {

    private Workspace w;

    private List<String> search(String query) {
        JsonNode hits = w.api().graphql("query($q: String!) { semanticSearch(query: $q, objectType: \"Note\", limit: 3) { similarity object { properties } } }",
                Map.of("q", query)).data("semanticSearch");
        return hits.valueStream().map(h -> h.at("/object/properties/text").asString()).toList();
    }

    @Test
    void objects_become_searchable_and_stay_up_to_date() {
        TestTenant tenant = newTenant();
        w = new Workspace(tenant.api());
        w.type("Note", "text:STRING", "read:BOOLEAN");
        String id = w.object("Note", Map.of("text", "invoice for the bakery"));
        w.object("Note", Map.of("text", "holiday in the mountains"));
        eventually(() -> search("text invoice for the bakery").size() == 2);
        assertThat(search("text invoice for the bakery").getFirst()).isEqualTo("invoice for the bakery");

        Object embeddedAt = embeddedAt(id);
        w.api().patch("/api/v1/objects/" + id, Map.of("read", true)).expect(200);
        assertThat(embeddedAt(id)).as("nothing to embed has changed").isEqualTo(embeddedAt);
        w.api().patch("/api/v1/objects/" + id, Map.of("text", "contract with the electrician")).expect(200);
        eventually(() -> search("text contract with the electrician").getFirst().equals("contract with the electrician"));

        w.api().delete("/api/v1/objects/" + id).expect(204);
        assertThat(search("text contract with the electrician")).containsExactly("holiday in the mountains");
    }

    private Object embeddedAt(String id) {
        return ownerJdbc.queryForObject("SELECT embedded_at FROM ontology_objects WHERE id = ?::uuid", Object.class, id);
    }

    @Test
    void vectors_of_another_model_are_not_used_and_get_replaced() {
        TestTenant tenant = newTenant();
        w = new Workspace(tenant.api());
        w.type("Note", "text:STRING");
        String id = w.object("Note", Map.of("text", "one"));
        eventually(() -> search("one").size() == 1);
        JsonNode model = w.api().get("/api/v1/embeddings/model").expect(200).json();
        assertThat(ownerJdbc.queryForObject("SELECT embedding_model FROM ontology_objects WHERE id = ?::uuid", String.class, id))
                .isEqualTo(model.path("model").asString());
        assertThat(model.path("dimension").asInt()).isEqualTo(384);
        assertThat(model.path("semantic").asBoolean()).isEqualTo(!model.path("model").asString().equals("hash-fallback"));

        ownerJdbc.update("UPDATE ontology_objects SET embedding_model = 'older-model' WHERE id = ?::uuid", id);
        assertThat(search("one")).isEmpty();
        w.api().post("/api/v1/embeddings/rebuild", null).expect(202);
        eventually(() -> search("one").size() == 1);
    }
}
