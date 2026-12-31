package com.nexoai.ontology.core.jobs;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Work that has to happen after the current transaction commits, and only then. */
@Component
@RequiredArgsConstructor
public class JobQueue {

    public static final String DEAD = "DEAD";
    /** Type of the job that looks for duplicates of objects. */
    public static final String RESOLVE = "RESOLVE";
    /** Computed properties of an object type have to be calculated again. */
    public static final String RECOMPUTE = "RECOMPUTE";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public void enqueue(String type, Object payload) {
        enqueue(type, null, payload, Duration.ZERO);
    }

    /** At most one job per type and key waits at any time; further ones are dropped. */
    public void enqueueOnce(String type, String key, Object payload) {
        enqueue(type, key, payload, Duration.ZERO);
    }

    public void enqueue(String type, String key, Object payload, Duration delay) {
        jdbc.update("""
                INSERT INTO jobs (type, dedup_key, payload, run_at)
                VALUES (?, ?, ?::jsonb, now() + ? * interval '1 millisecond')
                ON CONFLICT (tenant_id, type, dedup_key) WHERE status = 'PENDING' AND dedup_key IS NOT NULL DO NOTHING
                """, type, key, mapper.writeValueAsString(payload), delay.toMillis());
    }

    public void enqueueAll(String type, List<?> payloads) {
        jdbc.batchUpdate("INSERT INTO jobs (type, payload) VALUES (?, ?::jsonb)",
                payloads.stream().map(p -> new Object[]{type, mapper.writeValueAsString(p)}).toList());
    }

    /** Jobs that used up their attempts. */
    /** A job that failed too often and waits for a decision. */
    public record DeadJob(UUID id, String type, JsonNode payload, int attempts, String lastError, Instant createdAt) {}

    public List<DeadJob> dead(int limit) {
        return jdbc.query("""
                SELECT id, type, payload, attempts, last_error, created_at FROM jobs
                 WHERE status = 'DEAD' ORDER BY created_at DESC LIMIT ?
                """, (rs, i) -> new DeadJob(rs.getObject(1, UUID.class), rs.getString(2), mapper.readTree(rs.getString(3)), rs.getInt(4), rs.getString(5),
                rs.getObject(6, OffsetDateTime.class).toInstant()), limit);
    }

    public boolean retry(UUID id) {
        return jdbc.update("UPDATE jobs SET status = 'PENDING', attempts = 0, run_at = now() WHERE id = ? AND status = 'DEAD'",
                id) > 0;
    }

    public boolean discard(UUID id) {
        return jdbc.update("DELETE FROM jobs WHERE id = ? AND status = 'DEAD'", id) > 0;
    }
}
