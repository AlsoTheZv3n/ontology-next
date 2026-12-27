package com.nexoai.ontology.core.lineage;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Prunes {@code property_lineage} rows older than nexo.lineage.retention-days.
 *
 * Lineage volume grows linearly with change traffic — 1000 objects × 10 updates
 * × 5 fields is 18M rows/year. Without retention the table will eventually
 * dominate the DB's on-disk footprint and slow down read queries.
 *
 * The retention job runs once daily at 03:00 local time (off-peak) and prunes
 * in batches so the DELETE doesn't hold a table-wide lock. Partitioning is
 * the next step once > 10M rows; for now a scheduled DELETE is enough and
 * keeps operational surface small.
 */
@Component
@Slf4j
public class LineageRetentionJob {

    private static final int BATCH_SIZE = 5_000;

    private final SystemWork systemWork;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meterRegistry;

    @Value("${nexo.lineage.retention-days:365}")
    private int retentionDays;

    @Value("${nexo.lineage.retention.enabled:true}")
    private boolean enabled;

    public LineageRetentionJob(SystemWork systemWork, JdbcTemplate jdbc, MeterRegistry meterRegistry) {
        this.systemWork = systemWork;
        this.jdbc = jdbc;
        this.meterRegistry = meterRegistry;
    }

    @Scheduled(cron = "${nexo.lineage.retention.cron:0 0 3 * * *}")
    public void purge() {
        if (!enabled) return;
        if (retentionDays <= 0) {
            log.warn("lineage retention disabled (retention-days <= 0)");
            return;
        }
        try {
            long totalDeleted = 0;
            for (UUID tenant : systemWork.activeTenants()) {
                totalDeleted += TenantContext.callAs(tenant, "system:retention", this::purgeCurrentTenant);
            }
            if (meterRegistry != null && totalDeleted > 0) {
                meterRegistry.counter("nexo.lineage.retention.deleted").increment(totalDeleted);
            }
            log.info("Lineage retention: deleted {} rows older than {} days",
                    totalDeleted, retentionDays);
        } catch (Exception e) {
            log.warn("Lineage retention skipped: {}", e.getMessage());
        }
    }

    private long purgeCurrentTenant() {
        long deleted = 0;
        int lastBatch;
        do {
            lastBatch = jdbc.update("""
                    DELETE FROM property_lineage
                     WHERE id IN (
                         SELECT id FROM property_lineage
                          WHERE changed_at < NOW() - make_interval(days => ?)
                          LIMIT ?)
                    """, retentionDays, BATCH_SIZE);
            deleted += lastBatch;
        } while (lastBatch == BATCH_SIZE);
        return deleted;
    }
}
