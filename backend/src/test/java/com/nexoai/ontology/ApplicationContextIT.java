package com.nexoai.ontology;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** Boots the full application against a real Postgres and checks beans and migrations. */
@Testcontainers
@SpringBootTest
@ActiveProfiles("test")
class ApplicationContextIT {

    @SuppressWarnings("resource")  // Testcontainers manages lifecycle
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16")
                    .asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("nexo_test")
            .withUsername("nexo")
            .withPassword("nexo");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        // Redis is wired @ConditionalOnProperty — leave unset to skip.
        registry.add("nexo.cdc.enabled", () -> "false");
        registry.add("nexo.encryption.key",
                () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("nexo.llm.provider", () -> "none");
        registry.add("nexo.ml.fail-fast", () -> "false");
        // Disable auth for this smoke test — the point is context load, not security rules.
        registry.add("nexo.security.auth-enforced", () -> "false");
    }

    @org.springframework.beans.factory.annotation.Autowired
    ApplicationContext context;

    @org.springframework.beans.factory.annotation.Autowired
    Flyway flyway;

    @Test
    void context_loads_with_all_beans() {
        assertThat(context).isNotNull();
        // Sanity bound — we currently ship ~150+ beans. If this drops drastically,
        // something is being conditionally excluded that probably shouldn't be.
        assertThat(context.getBeanDefinitionCount()).isGreaterThan(100);
    }

    @Test
    void all_flyway_migrations_applied_successfully() {
        MigrationInfo[] applied = flyway.info().applied();
        assertThat(applied).isNotEmpty();
        assertThat(flyway.info().pending()).isEmpty();
        for (MigrationInfo m : applied) {
            assertThat(m.getState().isApplied())
                    .as("migration %s state %s", m.getVersion(), m.getState())
                    .isTrue();
        }
    }
}
