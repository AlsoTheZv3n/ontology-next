package com.nexoai.ontology.privacy;

import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import com.nexoai.ontology.support.Api;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Values that identify people never reach the database in clear, and can be found and changed all the same. */
class FieldEncryptionIT extends IntegrationTest {

    @Autowired
    FieldVault vault;

    private TestTenant tenant;
    private Workspace w;

    @BeforeEach
    void hospital() {
        tenant = newTenant();
        w = new Workspace(tenant.api());
        tenant.api().post("/api/v1/templates/fhir/install", null).expect(200);
        tenant.api().put("/api/v1/settings/medical-data", Map.of("syntheticOnly", true)).expect(200);
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "clinic", "connectorType", "PUSH", "synthetic", true)).expect(201);
    }

    private static Map<String, Object> patient(int i) {
        return Map.of("objectType", "Patient", "externalId", "Patient/MRN-77" + i, "properties", Map.of("identifier", "MRN-77" + i, "familyName", "Zwingliweg" + i,
                "givenName", "Adalberta" + i, "birthDate", "19" + (10 + i % 80) + "-02-03", "birthYear", 1910 + i % 80, "sex", "female", "street", "Kuhgasse " + i, "city", "Oberwil" + i,
                "phone", "+41 61 555 " + i));
    }

    private JsonNode push(List<?> items) {
        return tenant.api().post("/api/v1/objects/batch", Map.of("source", "clinic", "items", items)).expect(200).json();
    }

    /** Every column of every table with rows of the workspace, files included, that shows a text to someone who reads the database. */
    private List<String> columnsShowing(String... texts) {
        List<String> found = new ArrayList<>();
        SingleConnectionDataSource connection = new SingleConnectionDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        try {
            JdbcTemplate jdbc = new JdbcTemplate(connection);
            String[] patterns = Stream.of(texts).flatMap(t -> Stream.of(t, HexFormat.of().formatHex(t.getBytes(StandardCharsets.UTF_8)))).map(t -> "%" + t + "%").toArray(String[]::new);
            for (String table : jdbc.queryForList("""
                    SELECT c.table_name FROM information_schema.columns c JOIN information_schema.tables t ON t.table_name = c.table_name AND t.table_schema = c.table_schema
                     WHERE c.table_schema = 'public' AND c.column_name = 'tenant_id' AND t.table_type = 'BASE TABLE'
                    """, String.class)) {
                if (jdbc.queryForObject("SELECT count(*) FROM " + table + " x WHERE tenant_id = ? AND x::text ILIKE ANY(?)", Long.class, tenant.id(), patterns) == 0) continue;
                for (String column : jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ?", String.class, table)) {
                    for (String value : jdbc.queryForList("SELECT " + column + "::text FROM " + table + " WHERE tenant_id = ? AND " + column + "::text ILIKE ANY(?) LIMIT 1", String.class, tenant.id(), patterns)) {
                        found.add(table + "." + column);
                        System.out.println("In clear: " + table + "." + column + ": " + value.substring(0, Math.min(200, value.length())));
                    }
                }
            }
        } finally {
            connection.destroy();
        }
        return found;
    }

    private JsonNode find(String property, String operator, String value) {
        return w.search("Patient", "filter: {property: \"" + property + "\", operator: " + operator + ", value: " + value + "}");
    }

    private void quiet() {
        eventually(() -> ownerJdbc.queryForObject("SELECT count(*) FROM jobs WHERE tenant_id = ? AND status IN ('PENDING', 'RUNNING') AND run_at < now() + interval '1 minute'", Integer.class, tenant.id()) == 0);
    }

    @Test
    void no_table_names_a_person() {
        assertThat(push(IntStream.range(0, 30).mapToObj(FieldEncryptionIT::patient).toList()).path("created").asInt()).isEqualTo(30);
        push(List.of(patient(1), Map.of("objectType", "Patient", "externalId", "Patient/MRN-990", "properties", Map.of("identifier", "MRN-990", "familyName", "Zwingliweg990", "birthDate", "not a date"))));
        push(List.of(Map.of("objectType", "Encounter", "externalId", "e1", "properties", Map.of("status", "finished"),
                "links", List.of(Map.of("linkType", "encounter_of", "targetExternalId", "Patient/MRN-7799")))));
        String id = find("identifier", "EQUALS", "\"MRN-772\"").at("/items/0/id").asString();
        tenant.api().patch("/api/v1/objects/" + id, Map.of("familyName", "Zwingliweg-Married", "city", "Unterwil2")).expect(200);
        tenant.api().graphql("mutation { registerActionType(input: {apiName: \"move\", displayName: \"Move\", targetObjectType: \"Patient\"}) { id } }", Map.of()).data("registerActionType");
        tenant.api().graphql("mutation($p: JSON!) { executeAction(actionType: \"move\", objectId: \"" + id + "\", params: $p) { status } }", Map.of("p", Map.of("street", "Kuhgasse 99"))).data("executeAction");
        tenant.api().post("/api/v1/workflows", Map.of("name", "greet", "trigger", Map.of("type", "OBJECT_CREATED", "objectType", "Patient"),
                "steps", List.of(Map.of("type", "LOG", "message", "New: ${object.properties}")))).expect(201);
        push(List.of(patient(40)));
        String export = tenant.api().post("/api/v1/data/exports", Map.of("parts", List.of("OBJECTS", "HISTORY", "LINEAGE"))).expect(202).json().path("id").asString();
        eventually(() -> tenant.api().get("/api/v1/data/transfers/" + export).json().path("status").asString().equals("COMPLETED"));
        quiet();

        assertThat(columnsShowing("Zwingliweg", "Adalberta", "MRN-", "Kuhgasse", "Oberwil", "Unterwil", "+41 61 555", "-02-03")).isEmpty();
        assertThat(columnsShowing("female")).as("the search itself works").contains("ontology_objects.properties");

        assertThat(w.get(id).at("/properties/familyName").asString()).isEqualTo("Zwingliweg-Married");
        JsonNode lineage = tenant.api().get("/api/v1/lineage/" + id + "/familyName").expect(200).json();
        assertThat(lineage.get(0).path("oldValue").asString()).startsWith("hash:").isNotEqualTo(lineage.get(0).path("newValue").asString());
        assertThat(tenant.api().graphql("{ getObjectHistory(objectId: \"" + id + "\") { properties } }", Map.of()).data("getObjectHistory").toString()).contains("Zwingliweg2", "Zwingliweg-Married");
    }

    @Test
    void a_value_is_found_by_its_hash_and_nothing_else_is_possible() {
        push(IntStream.range(0, 5).mapToObj(FieldEncryptionIT::patient).toList());
        assertThat(w.values(find("identifier", "EQUALS", "\"MRN-771\""), "familyName")).containsExactly("Zwingliweg1");
        assertThat(w.values(find("birthDate", "EQUALS", "\"1912-02-03\""), "identifier")).containsExactly("MRN-772");
        assertThat(w.values(find("identifier", "IN", "[\"MRN-771\", \"MRN-774\", \"MRN-9\"]"), "identifier")).containsExactlyInAnyOrder("MRN-771", "MRN-774");
        assertThat(find("identifier", "NOT_EQUALS", "\"MRN-771\"").path("totalCount").asInt()).isEqualTo(4);
        assertThat(find("phone", "IS_NULL", "true").path("totalCount").asInt()).isZero();
        assertThat(find("identifier", "EQUALS", "\"mrn-771\"").path("totalCount").asInt()).isZero();
        for (String operator : List.of("CONTAINS", "GREATER_THAN", "LESS_OR_EQUAL")) {
            Api.Response refused = tenant.api().graphql("{ searchObjects(objectType: \"Patient\", filter: {property: \"familyName\", operator: " + operator + ", value: \"Z\"}) { totalCount } }", Map.of());
            assertThat(refused.body()).contains("familyName is encrypted");
        }
        assertThat(tenant.api().graphql("{ searchObjects(objectType: \"Patient\", sort: {property: \"familyName\"}) { totalCount } }", Map.of()).body()).contains("cannot be used for sorting");
        assertThat(tenant.api().graphql("{ aggregateObjects(objectType: \"Patient\", operation: COUNT, groupBy: \"city\") { group count } }", Map.of()).body()).contains("cannot be used for sorting");

        // The same record again is recognised by its id at the source, although that is encrypted too
        JsonNode again = push(List.of(patient(1)));
        assertThat(List.of(again.path("created").asInt(), again.path("unchanged").asInt())).containsExactly(0, 1);
        assertThat(push(List.of(Map.of("objectType", "Patient", "externalId", "Patient/MRN-771", "deleted", true))).path("deleted").asInt()).isEqualTo(1);
        assertThat(find("identifier", "EQUALS", "\"MRN-771\"").path("totalCount").asInt()).isZero();
        tenant.api().post("/api/v1/objects", Map.of("objectType", "Patient", "properties", Map.of("identifier", Map.of("$sealed", "1:AAAA")))).expect(422);
    }

    @Test
    void a_primary_key_that_names_a_person_stays_unique_without_being_shown() {
        w.type("Member", Map.of("properties", List.of(
                Map.of("apiName", "ahv", "displayName", "AHV", "dataType", "STRING", "isPrimaryKey", true, "isRequired", true, "sensitivity", "IDENTIFYING"),
                Map.of("apiName", "level", "displayName", "Level", "dataType", "STRING"))));
        String id = w.object("Member", Map.of("ahv", "756.1234.5678.97", "level", "gold"));
        assertThat(tenant.api().post("/api/v1/objects", Map.of("objectType", "Member", "properties", Map.of("ahv", "756.1234.5678.97"))).expect(409).body()).doesNotContain("756.1234");
        assertThat(columnsShowing("756.1234")).isEmpty();
        assertThat(w.get(id).at("/properties/ahv").asString()).isEqualTo("756.1234.5678.97");
    }

    @Test
    void data_stays_usable_while_the_key_changes() {
        push(IntStream.range(0, 400).mapToObj(FieldEncryptionIT::patient).toList());
        String id = find("identifier", "EQUALS", "\"MRN-777\"").at("/items/0/id").asString();
        quiet();
        eventually(() -> keys().equals(List.of("1 ACTIVE true")));
        String before = ownerJdbc.queryForObject("SELECT properties ->> 'familyName' FROM ontology_objects WHERE id = ?::uuid", String.class, id);

        tenant.api().post("/api/v1/privacy/keys", null).expect(202);
        int rounds = 0;
        do {
            assertThat(w.get(id).at("/properties/familyName").asString()).isEqualTo("Zwingliweg7");
            assertThat(find("identifier", "EQUALS", "\"MRN-77" + rounds % 400 + "\"").path("totalCount").asInt()).as("round " + rounds).isEqualTo(1);
            JsonNode written = push(List.of(patient(rounds % 400), patient(500 + rounds)));
            assertThat(List.of(written.path("created").asInt(), written.path("unchanged").asInt())).as("round " + rounds).containsExactly(1, 1);
            rounds++;
        } while (!keys().equals(List.of("2 ACTIVE true", "1 RETIRED true")) && rounds < 390);
        assertThat(keys()).containsExactly("2 ACTIVE true", "1 RETIRED true");
        System.out.printf("ENCRYPTION: rotation of %d patients, %d rounds of reading and writing meanwhile%n", 400 + rounds, rounds);

        assertThat(ownerJdbc.queryForObject("SELECT properties ->> 'familyName' FROM ontology_objects WHERE id = ?::uuid", String.class, id)).isNotEqualTo(before);
        for (String column : List.of("ontology_objects.properties", "object_history.properties", "object_sources.properties", "object_sources.external_ref")) {
            String[] parts = column.split("\\.");
            assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM " + parts[0] + " WHERE tenant_id = ? AND " + parts[1] + "::text ~ '(\"\\$sealed\": \"|sealed:)1:'", Integer.class, tenant.id()))
                    .as(column + " under the old key").isZero();
        }
        assertThat(w.get(id).at("/properties/familyName").asString()).isEqualTo("Zwingliweg7");
        assertThat(find("identifier", "EQUALS", "\"MRN-777\"").path("totalCount").asInt()).isEqualTo(1);
        assertThat(w.get(id).path("version").asInt()).as("no new version, because no value changed").isEqualTo(1);
    }

    private List<String> keys() {
        return tenant.api().get("/api/v1/privacy/keys").expect(200).json().valueStream()
                .map(k -> k.path("version").asInt() + " " + k.path("status").asString() + " " + k.path("sweptAt").isString()).toList();
    }

    @Test
    void values_that_exist_follow_when_a_property_becomes_identifying() {
        String type = w.type("Contact", "nick:STRING", "level:STRING");
        String id = w.object("Contact", Map.of("nick", "Quellwasser", "level", "gold"));
        assertThat(columnsShowing("Quellwasser")).contains("ontology_objects.properties", "property_lineage.new_value");
        String property = tenant.api().get("/api/v1/ontology/object-types/" + type).json().path("properties").valueStream()
                .filter(p -> p.path("apiName").asString().equals("nick")).findFirst().orElseThrow().path("id").asString();
        String path = "/api/v1/ontology/object-types/" + type + "/properties/" + property + "/sensitivity";
        tenant.api().put(path, Map.of("sensitivity", "IDENTIFYING")).expect(200);
        eventually(() -> columnsShowing("Quellwasser").isEmpty());
        assertThat(w.get(id).at("/properties/nick").asString()).isEqualTo("Quellwasser");

        tenant.api().put(path, Map.of("sensitivity", "NONE")).expect(200);
        eventually(() -> columnsShowing("Quellwasser").contains("ontology_objects.properties"));
        assertThat(w.values(w.search("Contact", "filter: {property: \"nick\", operator: CONTAINS, value: \"wasser\"}"), "nick")).containsExactly("Quellwasser");
    }

    @Test
    void a_person_is_erased_although_the_values_are_encrypted() {
        push(IntStream.range(0, 3).mapToObj(FieldEncryptionIT::patient).toList());
        String id = find("identifier", "EQUALS", "\"MRN-771\"").at("/items/0/id").asString();
        Map<String, Object> exact = Map.of("identifiers", List.of("MRN-771")), partial = Map.of("identifiers", List.of("Zwingliweg"), "mode", "PARTIAL");
        assertThat(tenant.api().post("/api/v1/privacy/erasure/preview", exact).expect(200).json().path("objects").size()).isEqualTo(1);
        assertThat(tenant.api().post("/api/v1/privacy/erasure/preview", partial).expect(200).json().path("objects").size()).isEqualTo(3);
        tenant.api().post("/api/v1/privacy/erasure", exact).expect(200);
        assertThat(w.get(id).path("properties").toString()).doesNotContain("MRN-771", "Zwingliweg1").contains("\"sex\":\"female\"");
        assertThat(tenant.api().graphql("{ getObjectHistory(objectId: \"" + id + "\") { properties } }", Map.of()).data("getObjectHistory").toString()).doesNotContain("MRN-771", "Zwingliweg1");
        assertThat(find("identifier", "EQUALS", "\"MRN-771\"").path("totalCount").asInt()).isZero();
        assertThat(find("identifier", "EQUALS", "\"MRN-772\"").path("totalCount").asInt()).isEqualTo(1);
    }

    @Test
    void a_value_cannot_be_moved_to_another_property_or_workspace() {
        UUID other = newTenant().id();
        UUID type = ownerJdbc.queryForObject("SELECT id FROM object_types WHERE tenant_id = ? AND api_name = 'Patient'", UUID.class, tenant.id());
        JsonNode sealed = TenantContext.callAs(tenant.id(), "test", () -> vault.sealer(type).seal(mapper.valueToTree(Map.of("familyName", "Muster"))));
        assertThat(TenantContext.callAs(tenant.id(), "test", () -> vault.open(sealed)).toString()).isEqualTo("{\"familyName\":\"Muster\"}");
        JsonNode moved = mapper.valueToTree(new HashMap<>(Map.of("givenName", sealed.path("familyName"))));
        assertThatThrownBy(() -> TenantContext.callAs(tenant.id(), "test", () -> vault.open(moved))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TenantContext.callAs(other, "test", () -> vault.open(sealed))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void links_wait_for_a_person_whose_id_is_encrypted() {
        push(List.of(Map.of("objectType", "Encounter", "externalId", "e7", "properties", Map.of("status", "finished"),
                "links", List.of(Map.of("linkType", "encounter_of", "targetExternalId", "Patient/MRN-777")))));
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM pending_links WHERE tenant_id = ?", Integer.class, tenant.id())).isEqualTo(1);
        push(List.of(patient(7)));
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM pending_links WHERE tenant_id = ?", Integer.class, tenant.id())).isZero();
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM object_links WHERE tenant_id = ?", Integer.class, tenant.id())).isEqualTo(1);
    }
}
