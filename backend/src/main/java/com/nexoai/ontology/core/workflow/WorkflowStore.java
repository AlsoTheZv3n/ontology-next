package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.json.StorableJson;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.workflow.WorkflowRun.Status;
import com.nexoai.ontology.core.workflow.WorkflowRun.StepResult;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Workflows and runs in the database. A run is executed by the job {@link WorkflowEngine#JOB}. */
@Repository
@RequiredArgsConstructor
class WorkflowStore implements SecretHolder {

    /** @param error if set, the run is recorded as failed and never starts */
    record NewRun(Workflow workflow, JsonNode trigger, int depth, String error) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final JobQueue jobs;
    private final WorkflowSecrets secrets;

    List<Workflow> all() {
        return jdbc.query("SELECT * FROM workflows ORDER BY name", this::workflow);
    }

    Workflow get(UUID id) {
        return jdbc.query("SELECT * FROM workflows WHERE id = ?", this::workflow, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Workflow", id));
    }

    Workflow getForUpdate(UUID id) {
        return jdbc.query("SELECT * FROM workflows WHERE id = ? FOR UPDATE", this::workflow, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Workflow", id));
    }

    List<Workflow> activeFor(List<String> triggerTypes) {
        return jdbc.query("SELECT * FROM workflows WHERE is_active AND trigger_type = ANY(?) ORDER BY created_at",
                this::workflow, (Object) triggerTypes.toArray(String[]::new));
    }

    void insert(Workflow w) {
        jdbc.update("""
                INSERT INTO workflows (id, name, description, trigger_type, trigger_config, steps, is_active, created_by, next_run_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?)
                """, w.id(), w.name(), w.description(), w.trigger().type().name(), config(w.trigger()), w.steps().toString(),
                w.active(), w.createdBy(), time(w.nextRunAt()));
    }

    void update(Workflow w) {
        jdbc.update("""
                UPDATE workflows SET name = ?, description = ?, trigger_type = ?, trigger_config = ?::jsonb, steps = ?::jsonb,
                       is_active = ?, next_run_at = ?, updated_at = now() WHERE id = ?
                """, w.name(), w.description(), w.trigger().type().name(), config(w.trigger()), w.steps().toString(), w.active(),
                time(w.nextRunAt()), w.id());
    }

    void delete(UUID id) {
        jdbc.update("DELETE FROM workflows WHERE id = ?", id);
    }

    /** Moves a schedule on. False if another instance was faster. */
    boolean moveSchedule(Workflow workflow, Instant next) {
        return jdbc.update("UPDATE workflows SET next_run_at = ? WHERE id = ? AND next_run_at = ?",
                time(next), workflow.id(), time(workflow.nextRunAt())) > 0;
    }

    @Override
    public int reseal() {
        int changed = 0;
        for (Workflow workflow : all()) {
            ArrayNode sealed = secrets.resealed(workflow.steps());
            if (!sealed.equals(workflow.steps())) {
                changed += jdbc.update("UPDATE workflows SET steps = ?::jsonb WHERE id = ? AND steps = ?::jsonb", sealed.toString(),
                        workflow.id(), workflow.steps().toString());
            }
        }
        return changed;
    }

    // Runs -----------------------------------------------------------------------------------------

    List<UUID> start(List<NewRun> runs) {
        List<Object[]> rows = new ArrayList<>();
        List<Map<String, UUID>> payloads = new ArrayList<>();
        List<UUID> ids = new ArrayList<>();
        for (NewRun run : runs) {
            UUID id = UUID.randomUUID();
            ids.add(id);
            rows.add(new Object[]{id, run.workflow().id(), run.error() == null ? "QUEUED" : "FAILED", run.trigger().toString(),
                    run.workflow().steps().toString(), run.depth(), TenantContext.getCurrentUser(), run.error(),
                    run.error() == null ? null : OffsetDateTime.now()});
            if (run.error() == null) payloads.add(Map.of("runId", id));
        }
        jdbc.batchUpdate("""
                INSERT INTO workflow_runs (id, workflow_id, status, trigger_data, steps, depth, created_by, error_message, finished_at)
                VALUES (?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?)
                """, rows);
        jobs.enqueueAll(WorkflowEngine.JOB, payloads);
        return ids;
    }

    /** Takes a run into work. Empty if it was cancelled or is finished. */
    Optional<WorkflowRun> begin(UUID id) {
        return jdbc.query("""
                UPDATE workflow_runs SET status = 'RUNNING', started_at = COALESCE(started_at, now()), resume_at = NULL
                 WHERE id = ? AND status IN ('QUEUED', 'WAITING', 'RUNNING') RETURNING *
                """, this::runRow, id).stream().findFirst();
    }

    /** Stores the progress. False if the run was cancelled meanwhile. */
    boolean save(UUID id, Status status, List<StepResult> results, int position, int attempt, String error, Instant resumeAt) {
        boolean finished = status == Status.COMPLETED || status == Status.FAILED;
        return jdbc.update("""
                UPDATE workflow_runs SET status = ?, step_results = ?::jsonb, current_step = ?, attempt = ?, error_message = left(?, 2000),
                       resume_at = ?, finished_at = CASE WHEN ? THEN now() END
                 WHERE id = ? AND status = 'RUNNING'
                """, status.name(), StorableJson.clean(mapper.valueToTree(results)).toString(), position, attempt, StorableJson.clean(error),
                time(resumeAt), finished, id) > 0;
    }

    boolean cancel(UUID id) {
        return jdbc.update("""
                UPDATE workflow_runs SET status = 'CANCELLED', finished_at = now(), resume_at = NULL
                 WHERE id = ? AND status IN ('QUEUED', 'WAITING', 'RUNNING')
                """, id) > 0;
    }

    WorkflowRun run(UUID id) {
        return jdbc.query("SELECT * FROM workflow_runs WHERE id = ?", this::runRow, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Run", id));
    }

    List<WorkflowRun> runs(UUID workflowId, int limit) {
        return jdbc.query("SELECT * FROM workflow_runs WHERE workflow_id = ? ORDER BY created_at DESC LIMIT ?", this::runRow,
                workflowId, Math.clamp(limit, 1, 200));
    }

    private Workflow workflow(ResultSet rs, int row) throws SQLException {
        ObjectNode trigger = (ObjectNode) mapper.readTree(rs.getString("trigger_config"));
        trigger.put("type", rs.getString("trigger_type"));
        return new Workflow(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("description"),
                mapper.treeToValue(trigger, Trigger.class), (ArrayNode) mapper.readTree(rs.getString("steps")), rs.getBoolean("is_active"),
                rs.getString("created_by"), instant(rs, "created_at"), instant(rs, "updated_at"), instant(rs, "next_run_at"));
    }

    private WorkflowRun runRow(ResultSet rs, int row) throws SQLException {
        String trigger = rs.getString("trigger_data");
        List<StepResult> results;
        try {
            results = mapper.readValue(rs.getString("step_results"), new TypeReference<>() {});
        } catch (JacksonException e) {
            results = List.of();   // written by an older version
        }
        return new WorkflowRun(rs.getObject("id", UUID.class), rs.getObject("workflow_id", UUID.class), Status.valueOf(rs.getString("status")),
                mapper.readTree(trigger == null ? "{}" : trigger), results, rs.getString("error_message"), rs.getString("created_by"),
                instant(rs, "created_at"), instant(rs, "started_at"), instant(rs, "finished_at"), instant(rs, "resume_at"),
                (ArrayNode) mapper.readTree(rs.getString("steps")), rs.getInt("current_step"), rs.getInt("attempt"), rs.getInt("depth"));
    }

    private String config(Trigger trigger) {
        ObjectNode config = mapper.valueToTree(trigger);
        config.remove("type");
        return config.toString();
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime time(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }
}
