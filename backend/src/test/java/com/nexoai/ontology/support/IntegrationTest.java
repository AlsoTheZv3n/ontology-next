package com.nexoai.ontology.support;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import com.nexoai.ontology.core.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Base for tests that run the whole application over HTTP: real Postgres and Redis, the runtime
 * role without RLS bypass, and authentication enforced. Containers and the application context
 * are shared by all subclasses, so every test works with tenants of its own ({@link #newTenant}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class IntegrationTest {

    protected static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("nexo_test")
            .withUsername("nexo_owner")
            .withPassword("owner")
            // Nobody needs the data after a crash, and the tests do not depend on how fast the disk is
            .withCommand("postgres", "-c", "fsync=off", "-c", "synchronous_commit=off", "-c", "full_page_writes=off")
            .withInitScript("postgres-init.sql");

    protected static final Network NETWORK = Network.newNetwork();

    protected static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withNetwork(NETWORK).withNetworkAliases("redis");

    /** Accepts every message, over STARTTLS as in production. */
    protected static final GreenMail MAIL = new GreenMail(new ServerSetup(0, "localhost", ServerSetup.PROTOCOL_SMTP));

    static {
        MAIL.start();
        POSTGRES.start();
        REDIS.start();
    }

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    private int port;

    @Autowired
    protected ObjectMapper mapper;

    /** Connection as the application sees the database: runtime role, bound to the current tenant. */
    @Autowired
    protected JdbcTemplate appJdbc;

    /** Connection as schema owner. Sees every tenant; use it to verify, not to act. */
    protected final JdbcTemplate ownerJdbc = new JdbcTemplate(new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

    protected Api anonymous;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "nexo_app");
        registry.add("spring.datasource.password", () -> "app");
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.mail.port", () -> MAIL.getSmtp().getPort());
    }

    @BeforeEach
    protected void createClient() {
        ownerJdbc.update("UPDATE plans SET max_requests_per_minute = 1000000");
        anonymous = new Api("http://localhost:" + port, null, mapper);
    }

    /** What a test leaves in the queue would keep the next ones waiting. */
    @AfterEach
    void dropPendingJobs() {
        ownerJdbc.update("DELETE FROM jobs WHERE status = 'PENDING'");
    }

    /** A tenant with one owner, and a client that is logged in as this owner. */
    public record TestTenant(UUID id, String slug, String email, String password, Api api) {}

    protected TestTenant newTenant() {
        return newTenant("t" + SEQUENCE.incrementAndGet() + "-" + UUID.randomUUID().toString().substring(0, 8));
    }

    protected TestTenant newTenant(String slug) {
        String email = "owner@" + slug + ".example";
        String password = "correct-horse-battery-" + slug;
        Api.Response r = anonymous.post("/api/auth/register", Map.of(
                "tenant", slug, "tenantName", slug, "email", email, "password", password));
        r.expect(200);
        return new TestTenant(UUID.fromString(r.json().path("tenant").path("id").asString()), slug, email, password,
                anonymous.withToken(r.json().path("accessToken").asString()));
    }

    /** Another user of the tenant, invited and logged in with this role. */
    protected Api newUser(TestTenant tenant, Role role) {
        String email = role.name().toLowerCase() + SEQUENCE.incrementAndGet() + "@" + tenant.slug() + ".example";
        String token = tenant.api().post("/api/v1/invitations", Map.of("email", email, "role", role))
                .expect(201).json().path("token").asString();
        return anonymous.withToken(anonymous.post("/api/auth/accept-invitation",
                Map.of("token", token, "password", "correct-horse-battery-staple"))
                .expect(200).json().path("accessToken").asString());
    }

    protected Api platformAdmin() {
        return anonymous.withToken(anonymous.post("/api/platform/auth/login",
                Map.of("email", "operator@nexo.example", "password", "platform-correct-horse"))
                .expect(200).json().path("accessToken").asString());
    }
}
