package com.nexoai.ontology.tenancy;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Two tenants on one stack: neither the API nor the database lets one see or touch the other. */
class TenantIsolationIT extends IntegrationTest {

    /** Tables without tenant data: catalogues, platform configuration and Flyway's own table. */
    private static final List<String> SHARED_TABLES = List.of("tenants", "plans", "connector_catalog",
            "object_type_templates", "connector_oauth_clients", "platform_users", "flyway_schema_history");

    @Autowired
    SystemWork systemWork;

    @Test
    void every_tenant_table_has_an_owner_column_and_an_enforced_policy() {
        List<Map<String, Object>> tables = ownerJdbc.queryForList("""
                SELECT c.relname AS name, c.relrowsecurity AS enabled, c.relforcerowsecurity AS forced,
                       EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = c.oid
                                  AND a.attname = 'tenant_id' AND a.attnotnull) AS owned,
                       (SELECT count(*) FROM pg_policy p WHERE p.polrelid = c.oid
                           AND p.polqual IS NOT NULL AND p.polwithcheck IS NOT NULL) AS policies
                  FROM pg_class c
                 WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
                """);
        assertThat(tables).hasSizeGreaterThan(30);
        assertThat(tables)
                .filteredOn(t -> !SHARED_TABLES.contains((String) t.get("name")))
                .allSatisfy(t -> assertThat(t)
                        .containsEntry("owned", true).containsEntry("enabled", true)
                        .containsEntry("forced", true).containsEntry("policies", 1L));
    }

    @Test
    void both_tenants_can_use_the_same_names_and_see_only_their_own_data() {
        TestTenant a = newTenant();
        TestTenant b = newTenant();
        UUID customerOfA = createCustomer(a, "Alpha AG");
        UUID customerOfB = createCustomer(b, "Beta GmbH");

        assertThat(names(a)).containsExactly("Alpha AG");
        assertThat(names(b)).containsExactly("Beta GmbH");
        assertThat(a.api().get("/api/v1/ontology/object-types").expect(200).json()).hasSize(1);

        assertThat(cannotSee(a, customerOfB)).isTrue();
        assertThat(cannotSee(b, customerOfA)).isTrue();
        assertThat(b.api().graphql("mutation($id: ID!){ deleteObject(objectId: $id) }",
                Map.of("id", customerOfA)).hasGraphQlErrors()).isTrue();
        assertThat(names(a)).containsExactly("Alpha AG");

        assertThat(ownerJdbc.queryForObject("SELECT tenant_id FROM ontology_objects WHERE id = ?",
                UUID.class, customerOfA)).isEqualTo(a.id());
    }

    @Test
    void plain_sql_is_limited_to_the_tenant_of_the_session() {
        TestTenant a = newTenant();
        TestTenant b = newTenant();
        UUID customerOfA = createCustomer(a, "Alpha AG");

        TenantContext.runAs(b.id(), "test", () -> {
            assertThat(appJdbc.queryForList("SELECT id FROM ontology_objects WHERE id = ?", customerOfA)).isEmpty();
            assertThat(appJdbc.update("UPDATE ontology_objects SET properties = '{}' WHERE id = ?", customerOfA)).isZero();
            assertThat(appJdbc.update("DELETE FROM ontology_objects WHERE id = ?", customerOfA)).isZero();
            assertThatThrownBy(() -> appJdbc.update(
                    "INSERT INTO saved_searches (tenant_id, user_email, name, query) VALUES (?, 'x', 'x', '{}')", a.id()))
                    .isInstanceOf(DataAccessException.class).hasMessageContaining("row-level security");
        });
    }

    @Test
    void without_a_tenant_nothing_is_visible_and_nothing_can_be_written() {
        createCustomer(newTenant(), "Alpha AG");

        assertThat(appJdbc.queryForObject("SELECT count(*) FROM ontology_objects", Long.class)).isZero();
        assertThat(appJdbc.queryForObject("SELECT count(*) FROM tenant_users", Long.class)).isZero();
        assertThatThrownBy(() -> appJdbc.update(
                "INSERT INTO saved_searches (user_email, name, query) VALUES ('x', 'x', '{}')"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(TenantContext::getTenantId).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void background_jobs_learn_only_identifiers_of_other_tenants() {
        TestTenant a = newTenant();
        UUID source = TenantContext.callAs(a.id(), "test", () -> appJdbc.queryForObject("""
                INSERT INTO data_source_definitions (api_name, display_name, connector_type, config, is_active, next_run_at)
                VALUES ('crm', 'CRM', 'CSV', '{}', true, '2999-01-01') RETURNING id
                """, UUID.class));

        assertThat(systemWork.claimSyncs(Instant.parse("2999-01-02T00:00:00Z"), 100, Duration.ofMinutes(1)))
                .contains(new SystemWork.Item(a.id(), source));
        ownerJdbc.update("UPDATE data_source_definitions SET is_active = false WHERE id = ?", source);
    }

    private UUID createCustomer(TestTenant tenant, String name) {
        tenant.api().post("/api/v1/ontology/object-types", Map.of(
                "apiName", "Customer", "displayName", "Customer",
                "properties", List.of(Map.of("apiName", "name", "displayName", "Name", "dataType", "STRING")))).expect(201);
        JsonNode created = tenant.api().graphql(
                "mutation($p: JSON!){ createObject(objectType: \"Customer\", properties: $p) { id } }",
                Map.of("p", Map.of("name", name))).data("createObject");
        return UUID.fromString(created.path("id").asString());
    }

    private List<String> names(TestTenant tenant) {
        JsonNode items = tenant.api().graphql(
                "{ searchObjects(objectType: \"Customer\") { items { properties } } }", Map.of())
                .data("searchObjects").path("items");
        return StreamSupport.stream(items.spliterator(), false)
                .map(i -> i.path("properties").path("name").asString()).toList();
    }

    /** True when the tenant does not get the object. */
    private boolean cannotSee(TestTenant tenant, UUID id) {
        var response = tenant.api().graphql("query($id: ID!){ getObject(id: $id) { id } }", Map.of("id", id));
        return response.hasGraphQlErrors() || response.json().path("data").path("getObject").isNull();
    }
}
