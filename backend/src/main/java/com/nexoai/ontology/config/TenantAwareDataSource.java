package com.nexoai.ontology.config;

import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * Binds every borrowed connection to the current tenant by setting {@code app.tenant_id}, which
 * the row-level security policies read (V33). Without a tenant the setting is reset and the
 * policies match no row.
 *
 * The binding happens when a connection is taken from the pool. Work for another tenant
 * therefore needs its own transaction.
 */
public class TenantAwareDataSource extends DelegatingDataSource {

    public TenantAwareDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection c = super.getConnection();
        applyTenantContext(c);
        return c;
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Connection c = super.getConnection(username, password);
        applyTenantContext(c);
        return c;
    }

    private void applyTenantContext(Connection c) throws SQLException {
        UUID tid = TenantContext.getTenantIdOrNull();
        try (Statement s = c.createStatement()) {
            if (tid != null) {
                s.execute("SET app.tenant_id = '" + tid + "'");
            } else {
                s.execute("RESET app.tenant_id");
            }
        }
    }
}
