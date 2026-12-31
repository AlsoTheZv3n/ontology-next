package com.nexoai.ontology.core.cdc;

import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.support.IntegrationTest;
import com.nexoai.ontology.support.SourceDatabase;
import com.nexoai.ontology.support.Workspace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.nexoai.ontology.support.Workspace.eventually;
import static org.assertj.core.api.Assertions.assertThat;

class CdcIT extends IntegrationTest {

    @Autowired
    StringRedisTemplate redis;
    @Autowired
    CdcProcessor processor;
    @Autowired
    DeadLetters deadLetters;
    @Autowired
    SystemWork systemWork;

    private final String name = UUID.randomUUID().toString().substring(0, 8);
    private final String stream = "test:cdc:" + name;
    private TestTenant tenant;
    private Workspace w;
    private CdcStream reader;

    @BeforeEach
    void tenant() {
        tenant = newTenant("cdc-" + name);
        w = new Workspace(tenant.api());
        w.type("Customer", "name:STRING*", "balance:DECIMAL", "since:DATETIME", "notes:STRING");
        reader = reader();
    }

    private CdcStream reader() {
        return new CdcStream(redis, new CdcProperties(true, stream, Map.of("shop", tenant.slug()), Duration.ofMillis(300)),
                processor, deadLetters, systemWork, mapper, new SimpleMeterRegistry());
    }

    @AfterEach
    void stop() throws InterruptedException {
        reader.stop();
    }

    private void source() {
        tenant.api().post("/api/v1/connectors", Map.of("apiName", "shop", "connectorType", "CDC", "targetObjectType", "Customer",
                "sourceTable", "public.customers", "config", Map.of("idColumn", "id"), "columnMapping", Map.of("updated_at", "since"))).expect(201);
    }

    private String event(String channel, String operation, String before, String after) {
        return "{\"before\": %s, \"after\": %s, \"source\": {\"name\": \"%s\", \"schema\": \"public\", \"table\": \"customers\", \"ts_ms\": 1}, \"op\": \"%s\"}"
                .formatted(before, after, channel, operation);
    }

    private void publish(String value) {
        redis.opsForStream().add(stream, Map.of("key", "{}", "value", value));
    }

    private JsonNode customers() {
        return w.search("Customer", "sort: {property: \"name\"}");
    }

    private boolean settled() {
        Long size = redis.opsForStream().size(stream);
        return size != null && size == 0;
    }

    /** From a row in another database through Debezium and Redis to an object. */
    @Test
    void debezium_delivers_changes_of_a_table() {
        source();
        SourceDatabase.start(NETWORK);
        var shop = SourceDatabase.jdbc();
        shop.execute("DROP TABLE IF EXISTS public.customers");
        shop.execute("CREATE TABLE public.customers (id serial PRIMARY KEY, name text NOT NULL, balance numeric(20,4), updated_at timestamptz)");
        shop.execute("INSERT INTO public.customers (name, balance, updated_at) VALUES ('Alpha', 12345678901.2345, '2026-01-01 10:00:00+01'), ('Beta', 1, NULL)");
        try (var debezium = new GenericContainer<>(DockerImageName.parse("quay.io/debezium/server:3.7.1.Final")).withNetwork(NETWORK)
                .withCopyFileToContainer(MountableFile.forHostPath("../docker/cdc/debezium.properties", 0644), "/debezium/config/application.properties")
                .withEnv(Map.of("REDIS_ADDRESS", "redis:6379", "REDIS_PASSWORD", "", "SOURCE_DB_HOST", "shop-db", "SOURCE_DB_USER", "reader",
                        "SOURCE_DB_PASSWORD", "s0urce-passw0rd", "SOURCE_DB_NAME", "shop", "CDC_CHANNEL", "shop", "CDC_TABLES", "public.customers",
                        "CDC_SLOT", "cdc_" + name.replace('-', '_'), "CDC_STREAM", stream))) {
            debezium.start();
            reader.start();
            try {
                Workspace.eventually(Duration.ofSeconds(90), () -> customers().path("totalCount").asInt() == 2);
            } catch (AssertionError e) {
                throw new AssertionError(debezium.getLogs(), e);
            }
            JsonNode alpha = customers().at("/items/0/properties");
            assertThat(alpha.path("balance").decimalValue()).isEqualByComparingTo("12345678901.2345");
            assertThat(alpha.path("since").asString()).isEqualTo("2026-01-01T09:00:00.000Z");

            shop.execute("UPDATE public.customers SET name = 'Alpha AG' WHERE id = 1");
            shop.execute("INSERT INTO public.customers (name) VALUES ('Gamma')");
            shop.execute("DELETE FROM public.customers WHERE id = 2");
            eventually(() -> w.values(customers(), "name").equals(List.of("Alpha AG", "Gamma")));
            assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM object_history WHERE tenant_id = ? AND change_source = 'CDC'", Integer.class,
                    tenant.id())).isEqualTo(5);
        } finally {
            shop.execute("SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE NOT active");
        }
    }

    @Test
    void events_keep_their_order_and_failures_can_be_repeated() {
        source();
        for (int i = 0; i < 50; i++) publish(event("shop", i == 0 ? "c" : "u", "null", "{\"id\": 1, \"name\": \"v" + i + "\"}"));
        publish(event("shop", "c", "null", "{\"id\": 2, \"name\": null}"));
        publish(event("shop", "c", "null", "{\"id\": 3, \"name\": \"gone\"}"));
        publish(event("shop", "d", "{\"id\": 3}", "null"));
        publish(event("shop", "u", "{\"id\": 1}", "{\"id\": 1, \"name\": \"final\", \"notes\": \"__debezium_unavailable_value\"}"));
        publish(event("shop", "u", "{\"id\": 1, \"notes\": \"long text\"}", "{\"id\": 1, \"name\": \"final\", \"notes\": \"__debezium_unavailable_value\", \"blob\": \"__debezium_unavailable_value\"}"));
        publish("{\"payload\": " + event("shop", "c", "null", "{\"id\": 4, \"name\": \"with schema\"}") + "}");
        reader.start();
        eventually(this::settled);
        assertThat(w.values(customers(), "name")).containsExactly("final", "with schema");
        assertThat(w.values(customers(), "notes")).contains("long text");

        JsonNode failed = tenant.api().get("/api/v1/cdc/dlq").expect(200).json();
        assertThat(failed.size()).isEqualTo(2);
        JsonNode withoutName = failed.valueStream().filter(e -> e.at("/event/after/id").asInt() == 2).findFirst().orElseThrow();
        assertThat(withoutName.path("error").asString()).contains("name").contains("required");
        assertThat(failed.toString()).contains("REPLICA IDENTITY FULL");
        String path = "/api/v1/cdc/dlq/" + withoutName.path("id").asString();
        tenant.api().post(path + "/replay", null).expect(422);
        ((ObjectNode) withoutName.at("/event/after")).put("name", "repaired");
        ownerJdbc.update("UPDATE cdc_dead_letter_queue SET event_data = ?::jsonb WHERE id = ?::uuid", withoutName.path("event").toString(), withoutName.path("id").asString());
        tenant.api().post(path + "/replay", null).expect(204);
        tenant.api().post(path + "/replay", null).expect(404);
        assertThat(w.values(customers(), "name")).contains("repaired");
    }

    @Test
    void events_reach_only_the_tenant_the_operator_assigned() {
        source();
        TestTenant other = newTenant();
        new Workspace(other.api()).type("Customer", "name:STRING*");
        other.api().post("/api/v1/connectors", Map.of("apiName", "shop", "connectorType", "CDC", "targetObjectType", "Customer",
                "sourceTable", "public.customers", "config", Map.of("idColumn", "id"))).expect(201);
        publish(event("shop", "c", "null", "{\"id\": 1, \"name\": \"mine\"}"));
        publish(event("unknown", "c", "null", "{\"id\": 2, \"name\": \"nobody's\"}"));
        publish("not json");
        reader.start();
        eventually(this::settled);
        assertThat(w.values(customers(), "name")).containsExactly("mine");
        assertThat(new Workspace(other.api()).search("Customer", "").path("totalCount").asInt()).isZero();
        assertThat(redis.opsForStream().size(stream + ":unrouted")).isEqualTo(2);
    }

    @Test
    void another_instance_finishes_what_a_stopped_one_had_read() throws InterruptedException {
        source();
        publish(event("shop", "c", "null", "{\"id\": 1, \"name\": \"first\"}"));
        redis.opsForStream().createGroup(stream, ReadOffset.from("0"), CdcStream.GROUP);
        assertThat(redis.opsForStream().read(Consumer.from(CdcStream.GROUP, "stopped"), StreamOffset.create(stream, ReadOffset.lastConsumed()))).hasSize(1);
        publish(event("shop", "u", "null", "{\"id\": 1, \"name\": \"second\"}"));
        CdcStream standby = reader();
        reader.start();
        eventually(this::settled);
        assertThat(w.values(customers(), "name")).containsExactly("second");
        assertThat(ownerJdbc.queryForObject("SELECT count(*) FROM object_history WHERE tenant_id = ?", Integer.class, tenant.id())).isEqualTo(2);

        // The second reader waits until the first one gives up the lock
        standby.start();
        reader.stop();
        publish(event("shop", "u", "null", "{\"id\": 1, \"name\": \"third\"}"));
        eventually(this::settled);
        assertThat(w.values(customers(), "name")).containsExactly("third");
        standby.stop();
    }
}
