package com.nexoai.ontology.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A customer's database, separate from the platform's own. */
public final class SourceDatabase {

    private static PostgreSQLContainer container;

    private SourceDatabase() {}

    public static synchronized PostgreSQLContainer start(Network network) {
        if (container == null) {
            container = new PostgreSQLContainer("postgres:16").withDatabaseName("shop").withUsername("reader").withPassword("s0urce-passw0rd")
                    .withNetwork(network).withNetworkAliases("shop-db").withCommand("postgres", "-c", "wal_level=logical");
            container.start();
        }
        return container;
    }

    public static JdbcTemplate jdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword()));
    }

    public static String url() {
        return "jdbc:postgresql://localhost:" + container.getMappedPort(5432) + "/shop";
    }
}
