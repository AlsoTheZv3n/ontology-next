package com.nexoai.ontology.core.tenant;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Tells background jobs which rows are due, across all tenants.
 *
 * This is the only code that looks beyond one tenant. It goes through SECURITY DEFINER functions
 * (V33) that return identifiers and nothing else; the job enters the tenant of each row with
 * {@link TenantContext#runAs} before it reads or writes data.
 */
@Component
@RequiredArgsConstructor
public class SystemWork {

    public record Item(UUID tenantId, UUID id) {}

    private final JdbcTemplate jdbc;

    public List<UUID> activeTenants() {
        return jdbc.queryForList("SELECT id FROM tenants WHERE is_active ORDER BY id", UUID.class);
    }

    public List<Item> activeDataSources() {
        return items("SELECT * FROM system_active_data_sources()");
    }

    public List<Item> dataSourcesForTable(String sourceTable) {
        return items("SELECT * FROM system_data_source_for_table(?)", sourceTable);
    }

    public List<Item> pendingNotifications(int maxAttempts, int limit) {
        return items("SELECT * FROM system_pending_notifications(?, ?)", maxAttempts, limit);
    }

    public List<Item> dueWorkflowRuns(int limit) {
        return items("SELECT * FROM system_due_workflow_runs(?)", limit);
    }

    private List<Item> items(String sql, Object... args) {
        return jdbc.query(sql, (rs, i) -> new Item(rs.getObject("tenant_id", UUID.class),
                rs.getObject("id", UUID.class)), args);
    }
}
