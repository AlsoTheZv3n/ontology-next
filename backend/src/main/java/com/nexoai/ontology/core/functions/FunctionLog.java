package com.nexoai.ontology.core.functions;

import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Records every execution of a formula of a workspace, with its duration and outcome. */
@Component
@RequiredArgsConstructor
public class FunctionLog {

    public enum Use {
        /** A computed property. Executions with the same outcome in one transaction become one entry. */
        PROPERTY,
        WORKFLOW,
        TEST
    }

    /**
     * @param formula    name of a function, or type and property as in {@code Patient.bmi}
     * @param executions how many executions the entry stands for
     * @param objectId   one of the objects
     * @param error      what went wrong with it; null if nothing did
     */
    public record Entry(String formula, Use usedIn, boolean ok, int executions, long totalMicros, long maxMicros, UUID objectId, UUID runId, String error, String executedBy, Instant executedAt) {}

    private record Key(String formula, boolean ok) {}

    private static final class Sum {
        int executions;
        long total, max;
        UUID objectId;
        String error;
    }

    private static final int MAX_ERROR = 1000;

    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;

    /** Is stored at once, also if the caller fails because of the error. */
    void record(String formula, Use use, UUID runId, long nanos, String error) {
        TransactionTemplate own = new TransactionTemplate(transactions);
        own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        long micros = nanos / 1000;
        own.executeWithoutResult(status -> write(formula, use, error == null, 1, micros, micros, null, runId, error));
    }

    /** Is stored together with the object, at the end of the transaction that writes it. */
    void property(String formula, UUID objectId, long nanos, String error) {
        Sum sum = sums().computeIfAbsent(new Key(formula, error == null), k -> new Sum());
        long micros = nanos / 1000;
        sum.executions++;
        sum.total += micros;
        sum.max = Math.max(sum.max, micros);
        if (sum.objectId == null) {
            sum.objectId = objectId;
            sum.error = error;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Key, Sum> sums() {
        Map<Key, Sum> known = (Map<Key, Sum>) TransactionSynchronizationManager.getResource(this);
        if (known != null) return known;
        Map<Key, Sum> sums = new LinkedHashMap<>();
        TransactionSynchronizationManager.bindResource(this, sums);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void suspend() {
                TransactionSynchronizationManager.unbindResource(FunctionLog.this);
            }

            @Override
            public void resume() {
                TransactionSynchronizationManager.bindResource(FunctionLog.this, sums);
            }

            @Override
            public void beforeCommit(boolean readOnly) {
                sums.forEach((key, s) -> write(key.formula(), Use.PROPERTY, key.ok(), s.executions, s.total, s.max, s.objectId, null, s.error));
            }

            @Override
            public void afterCompletion(int status) {
                TransactionSynchronizationManager.unbindResourceIfPossible(FunctionLog.this);
            }
        });
        return sums;
    }

    private void write(String formula, Use use, boolean ok, int executions, long total, long max, UUID objectId, UUID runId, String error) {
        jdbc.update("""
                INSERT INTO function_executions (formula, used_in, outcome, executions, total_us, max_us, object_id, run_id, error, executed_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, formula, use.name(), ok ? "OK" : "FAILED", executions, total, max, objectId, runId, error == null || error.length() <= MAX_ERROR ? error : error.substring(0, MAX_ERROR),
                TenantContext.getCurrentUser());
    }

    /** Newest first. @param formula null for all */
    @Transactional(readOnly = true)
    public List<Entry> read(String formula, int limit) {
        return jdbc.query("SELECT * FROM function_executions WHERE (?::text IS NULL OR formula = ?) ORDER BY id DESC LIMIT ?", (rs, i) -> new Entry(rs.getString("formula"), Use.valueOf(rs.getString("used_in")),
                rs.getString("outcome").equals("OK"), rs.getInt("executions"), rs.getLong("total_us"), rs.getLong("max_us"), rs.getObject("object_id", UUID.class), rs.getObject("run_id", UUID.class),
                rs.getString("error"), rs.getString("executed_by"), rs.getObject("executed_at", OffsetDateTime.class).toInstant()), formula, formula, Math.clamp(limit, 1, 500));
    }

    @Transactional
    int trim(Instant before) {
        return jdbc.update("DELETE FROM function_executions WHERE executed_at < ?", before.atOffset(java.time.ZoneOffset.UTC));
    }
}
