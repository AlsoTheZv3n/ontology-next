package com.nexoai.ontology.object;

import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.Workspace;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntFunction;

/**
 * Measures the object API on 100 000 objects and 300 000 links. Not part of the build; run it with
 * {@code mvn verify -Dit.test=ObjectBenchmark}.
 */
class ObjectBenchmark extends IntegrationTest {

    private static final int OBJECTS = 100_000, LINKS = 300_000, WARM_UP = 100, CALLS = 500;

    @Test
    void create_search_and_traverse() {
        TestTenant tenant = newTenant();
        ownerJdbc.update("UPDATE tenants SET max_objects = 10000000");
        Workspace w = new Workspace(tenant.api());
        String type = w.type("Company", "name:STRING", "email:STRING", "city:STRING", "revenue:DECIMAL");
        w.linkType("supplies", type, type, "MANY_TO_MANY");
        UUID linkType = ownerJdbc.queryForObject("SELECT id FROM link_types WHERE tenant_id = ?", UUID.class, tenant.id());
        long start = System.nanoTime();
        ownerJdbc.update("""
                INSERT INTO ontology_objects (tenant_id, object_type_id, properties, blocking_keys, created_at, updated_at)
                SELECT ?, ?, jsonb_build_object('name', 'Company ' || md5(i::text), 'email', 'c' || i || '@example.com', 'city', 'City ' || i % 500, 'revenue', i),
                       ARRAY['email:c' || i || '@example.com', 'name:' || left(md5(i::text), 4)], now(), now()
                  FROM generate_series(1, ?) i
                """, tenant.id(), UUID.fromString(type), OBJECTS);
        ownerJdbc.update("""
                WITH o AS (SELECT id, row_number() OVER (ORDER BY id) AS n FROM ontology_objects WHERE tenant_id = ?)
                INSERT INTO object_links (tenant_id, link_type_id, source_id, target_id)
                SELECT ?, ?, a.id, b.id FROM generate_series(0, ? - 1) i
                  JOIN o a ON a.n = i % ? + 1 JOIN o b ON b.n = (i::bigint * 7919 + i / ? * 104729 + 13) % ? + 1
                ON CONFLICT DO NOTHING
                """, tenant.id(), tenant.id(), linkType, LINKS, OBJECTS, OBJECTS, OBJECTS);
        ownerJdbc.execute("ANALYZE ontology_objects");
        ownerJdbc.execute("ANALYZE object_links");
        Integer links = ownerJdbc.queryForObject("SELECT count(*) FROM object_links WHERE tenant_id = ?", Integer.class, tenant.id());
        System.out.printf("BENCH data: %d objects, %d links in %d s%n", OBJECTS, links, (System.nanoTime() - start) / 1_000_000_000);

        List<String> ids = ownerJdbc.queryForList("SELECT id::text FROM ontology_objects WHERE tenant_id = ? LIMIT 5000", String.class, tenant.id());
        IntFunction<String> any = i -> ids.get(ThreadLocalRandom.current().nextInt(ids.size()));
        measure("create", i -> w.object("Company", Map.of("name", "New " + UUID.randomUUID(), "email", UUID.randomUUID() + "@example.com", "revenue", i)));
        measure("get by id", i -> query(tenant, "{ getObject(id: \"" + any.apply(i) + "\") { id properties } }"));
        measure("filter + sort", i -> query(tenant, "{ searchObjects(objectType: \"Company\", filter: [{property: \"city\", operator: EQUALS, value: \"City "
                + i % 500 + "\"}], pagination: {limit: 50}) { items { id } } }"));
        for (int depth = 1; depth <= 3; depth++) {
            int d = depth;
            measure("traverse " + depth, i -> query(tenant, "{ traverseLinks(objectId: \"" + any.apply(i) + "\", linkType: \"supplies\", depth: " + d + ") { id } }"));
        }
        measure("graph 3 hops", i -> query(tenant, "{ loadObjectGraph(rootObjectId: \"" + any.apply(i) + "\", depth: 3) { nodes { id } } }"));
    }

    private static String query(TestTenant tenant, String query) {
        var response = tenant.api().graphql(query, Map.of());
        if (response.hasGraphQlErrors()) throw new AssertionError(response.body());
        return response.body();
    }

    private static void measure(String name, IntFunction<String> call) {
        for (int i = 0; i < WARM_UP; i++) call.apply(i);
        long[] micros = new long[CALLS];
        for (int i = 0; i < CALLS; i++) {
            long start = System.nanoTime();
            call.apply(i);
            micros[i] = (System.nanoTime() - start) / 1000;
        }
        Arrays.sort(micros);
        System.out.printf("BENCH %-14s p50 %.1f ms, p95 %.1f ms, p99 %.1f ms%n", name, micros[CALLS / 2] / 1000.0,
                micros[CALLS * 95 / 100] / 1000.0, micros[CALLS * 99 / 100] / 1000.0);
    }
}
