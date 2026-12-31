package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.expression.Template;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.workflow.WorkflowStore.NewRun;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Definition, start and cancellation of workflows. {@link WorkflowEngine} executes them. */
@Service
@Transactional
public class WorkflowService {

    private static final Set<String> COMMON_FIELDS = Set.of("name", "type", "retry", "timeoutSeconds", "continueOnError", "then", "else");

    private final WorkflowStore store;
    private final WorkflowSecrets secrets;
    private final SchemaCatalog schema;
    private final AuditEventService audit;
    private final Clock clock;
    private final Map<String, WorkflowStep> steps;

    WorkflowService(WorkflowStore store, WorkflowSecrets secrets, SchemaCatalog schema, AuditEventService audit, Clock clock,
                    List<WorkflowStep> steps) {
        this.store = store;
        this.secrets = secrets;
        this.schema = schema;
        this.audit = audit;
        this.clock = clock;
        this.steps = new TreeMap<>(steps.stream().collect(Collectors.toMap(WorkflowStep::type, Function.identity())));
    }

    @Transactional(readOnly = true)
    public List<Workflow> all() {
        return store.all().stream().map(this::masked).toList();
    }

    @Transactional(readOnly = true)
    public Workflow get(UUID id) {
        return masked(store.get(id));
    }

    public Workflow create(String name, String description, Trigger trigger, ArrayNode definition, boolean active) {
        Workflow workflow = checked(new Workflow(UUID.randomUUID(), name, description, trigger == null ? Trigger.MANUAL : trigger,
                named(definition), active, TenantContext.getCurrentUser(), null, null, null), JsonNodeFactory.instance.arrayNode());
        save(() -> store.insert(workflow), name);
        audit.record("CONFIG", "WORKFLOW_CREATED", "workflow", workflow.id(), Map.of("name", name));
        return get(workflow.id());
    }

    /** Runs that have started keep the steps they started with. */
    public Workflow update(UUID id, String name, String description, Trigger trigger, ArrayNode definition, boolean active) {
        Workflow old = store.getForUpdate(id);
        Workflow workflow = checked(new Workflow(id, name, description, trigger == null ? Trigger.MANUAL : trigger, named(definition),
                active, old.createdBy(), old.createdAt(), null, null), old.steps());
        save(() -> store.update(workflow), name);
        audit.record("CONFIG", "WORKFLOW_CHANGED", "workflow", id, Map.of("name", name, "active", active));
        return get(id);
    }

    public void delete(UUID id) {
        Workflow workflow = store.getForUpdate(id);
        store.delete(id);
        audit.record("CONFIG", "WORKFLOW_DELETED", "workflow", id, Map.of("name", workflow.name()));
    }

    /** Starts a run in the background, whatever the trigger of the workflow is. */
    public WorkflowRun start(UUID id, JsonNode data) {
        Workflow workflow = store.get(id);
        if (!workflow.active()) throw new OntologyException(ErrorCode.CONFLICT, "The workflow is switched off");
        JsonNode trigger = data == null || data.isNull() ? JsonNodeFactory.instance.objectNode() : data;
        return store.run(store.start(List.of(new NewRun(workflow, trigger, 0, null))).getFirst());
    }

    @Transactional(readOnly = true)
    public List<WorkflowRun> runs(UUID workflowId, int limit) {
        store.get(workflowId);
        return store.runs(workflowId, limit);
    }

    @Transactional(readOnly = true)
    public WorkflowRun run(UUID id) {
        return store.run(id);
    }

    /** A step that is being executed is finished, but nothing follows it. */
    public WorkflowRun cancel(UUID runId) {
        WorkflowRun run = store.run(runId);
        if (!store.cancel(runId)) throw new OntologyException(ErrorCode.CONFLICT, "The run is " + run.status() + " already");
        audit.record("CONFIG", "WORKFLOW_RUN_CANCELLED", "workflow_run", runId, Map.of("workflow", run.workflowId()));
        return store.run(runId);
    }

    // Checks ---------------------------------------------------------------------------------------

    private Workflow checked(Workflow w, ArrayNode storedSteps) {
        Program program;
        try {
            program = Program.compile(w.steps());
        } catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
        if (program.size() == 0) throw invalid("A workflow needs at least one step");
        Set<String> names = new HashSet<>();
        for (Program.Instruction instruction : program.all()) {
            if (!instruction.name().matches("[\\p{L}_][\\p{L}\\p{N}_ -]{0,59}")) {
                throw WorkflowStep.invalid(instruction.step(), "a name starts with a letter and has up to 60 letters, digits, spaces, _ or -");
            }
            if (!names.add(instruction.name())) throw WorkflowStep.invalid(instruction.step(), "the name occurs twice");
            checkStep(instruction.step());
        }
        checkTrigger(w.trigger());
        Instant next = w.trigger().type() == Trigger.Type.SCHEDULE && w.active() ? next(w.trigger().cron(), clock.instant()) : null;
        return w.withSteps(secrets.sealed(w.steps(), storedSteps)).withNextRunAt(next);
    }

    private void checkStep(ObjectNode step) {
        String type = step.path("type").asString("");
        WorkflowStep kind = steps.get(type);
        if (kind == null) throw WorkflowStep.invalid(step, "unknown type '" + type + "'. Available are " + String.join(", ", steps.keySet()));
        try {
            step.properties().forEach(field -> {
                if (kind.formulas().contains(field.getKey())) Expression.parse(field.getValue().asString(""));
                else if (!COMMON_FIELDS.contains(field.getKey())) Template.check(field.getValue());
            });
        } catch (OntologyException e) {
            throw WorkflowStep.invalid(step, e.getMessage());
        }
        number(step, step.path("timeoutSeconds"), "timeoutSeconds", 1, 300);
        JsonNode retry = step.path("retry");
        number(step, retry.path("attempts"), "retry.attempts", 1, 10);
        number(step, retry.path("backoffSeconds"), "retry.backoffSeconds", 1, 3600);
        kind.check(step);
    }

    private static void number(ObjectNode step, JsonNode value, String name, int min, int max) {
        if (value.isMissingNode()) return;
        if (!value.isIntegralNumber() || value.asInt(0) < min || value.asInt(0) > max) {
            throw WorkflowStep.invalid(step, name + " has to be between " + min + " and " + max);
        }
    }

    private void checkTrigger(Trigger trigger) {
        if (trigger.type() == null) throw invalid("The trigger needs a type");
        if (trigger.condition() != null) Expression.parse(trigger.condition());
        if (trigger.onObject()) {
            if (trigger.objectType() == null) throw invalid("The trigger needs an objectType");
            TypeDefinition type = schema.type(trigger.objectType());
            for (String property : trigger.properties() == null ? List.<String>of() : trigger.properties()) {
                if (type.property(property).isEmpty()) throw invalid(property + " is not a property of " + type.name());
            }
        }
        if (trigger.onLink()) {
            if (trigger.linkType() == null) throw invalid("The trigger needs a linkType");
            schema.link(trigger.linkType());
        }
        if (trigger.type() == Trigger.Type.SCHEDULE) {
            Instant first = next(trigger.cron(), clock.instant());
            if (next(trigger.cron(), first).isBefore(first.plusSeconds(60))) throw invalid("A workflow can start once a minute at most");
        }
    }

    static Instant next(String cron, Instant after) {
        try {
            return CronExpression.parse(cron == null ? "" : cron).next(after.atOffset(ZoneOffset.UTC)).toInstant();
        } catch (IllegalArgumentException | NullPointerException e) {
            throw invalid("Not a valid schedule. Example for every hour: 0 0 * * * *");
        }
    }

    /** Every step gets a name, because results and secrets are found by it. */
    private static ArrayNode named(ArrayNode definition) {
        if (definition == null) throw invalid("A workflow needs steps");
        int[] number = {0};
        return Program.mapped(definition, step -> {
            number[0]++;
            if (step.path("name").asString("").isBlank()) step.put("name", "step-" + number[0]);
        });
    }

    private Workflow masked(Workflow w) {
        return w.withSteps(secrets.masked(w.steps()));
    }

    private static void save(Runnable write, String name) {
        try {
            write.run();
        } catch (DuplicateKeyException e) {
            throw new OntologyException(ErrorCode.CONFLICT, "There is already a workflow with the name " + name);
        }
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
