package com.nexoai.ontology;

import com.nexoai.ontology.support.IntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** The application starts against an empty database, applies all migrations and reports healthy. */
class ApplicationContextIT extends IntegrationTest {

    @Autowired
    Flyway flyway;

    @Test
    void all_migrations_are_applied() {
        assertThat(flyway.info().applied()).isNotEmpty();
        assertThat(flyway.info().pending()).isEmpty();
    }

    @Test
    void health_is_up_without_a_token() {
        assertThat(anonymous.get("/actuator/health").expect(200).json().path("status").asString()).isEqualTo("UP");
    }
}
