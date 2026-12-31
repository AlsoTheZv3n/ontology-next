package com.nexoai.ontology.config;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Refuses to start when the runtime database role is exempt from row-level security. */
@Component
@RequiredArgsConstructor
public class RowLevelSecurityGuard implements SmartInitializingSingleton {

    private final JdbcTemplate jdbc;

    @Override
    public void afterSingletonsInstantiated() {
        Boolean exempt = jdbc.queryForObject(
                "SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user", Boolean.class);
        if (!Boolean.FALSE.equals(exempt)) {
            throw new IllegalStateException("The runtime database role bypasses row-level security. "
                    + "Connect as nexo_app (DB_USERNAME) and keep the owner role for migrations "
                    + "(DB_MIGRATION_USERNAME).");
        }
    }
}
