package com.nexoai.ontology.core.tenant;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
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

    /** A claimed job; the caller has to finish it before the lease ends. */
    public record Job(UUID id, UUID tenantId, String type, String payload, int attempts) {}

    private final JdbcTemplate jdbc;

    public List<UUID> activeTenants() {
        return jdbc.queryForList("SELECT id FROM tenants WHERE is_active ORDER BY id", UUID.class);
    }

    public Optional<UUID> tenantByName(String name) {
        return jdbc.queryForList("SELECT id FROM tenants WHERE is_active AND api_name = ?", UUID.class, name).stream().findFirst();
    }

    /** Data sources that are due. They are reserved for the caller until the lease ends. */
    public List<Item> claimSyncs(Instant now, int limit, Duration lease) {
        return items("SELECT * FROM system_claim_syncs(?, ?, ? * interval '1 second')", now.atOffset(ZoneOffset.UTC), limit, lease.toSeconds());
    }

    /** Data sources that delivered nothing for longer than expected. Each one is returned once. */
    public List<Item> markOverdueSources(Instant now) {
        return items("SELECT * FROM system_mark_overdue_sources(?)", now.atOffset(ZoneOffset.UTC));
    }

    /** Workflows whose schedule is due. They stay due until their next time is set. */
    public List<Item> dueWorkflows(Instant now, int limit) {
        return items("SELECT * FROM system_due_workflows(?, ?)", now.atOffset(ZoneOffset.UTC), limit);
    }

    public List<Job> claimJobs(int limit, Duration lease) {
        return jdbc.query("SELECT * FROM system_claim_jobs(?, ? * interval '1 second')",
                (rs, i) -> new Job(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                        rs.getString("type"), rs.getString("payload"), rs.getInt("attempts")),
                limit, lease.toSeconds());
    }

    /** Object types with objects that have no embedding of this model; {@code id} is the type. */
    public List<Item> staleEmbeddings(String model) {
        return items("SELECT * FROM system_stale_embeddings(?)", model);
    }

    private List<Item> items(String sql, Object... args) {
        return jdbc.query(sql, (rs, i) -> new Item(rs.getObject("tenant_id", UUID.class),
                rs.getObject("id", UUID.class)), args);
    }
}
