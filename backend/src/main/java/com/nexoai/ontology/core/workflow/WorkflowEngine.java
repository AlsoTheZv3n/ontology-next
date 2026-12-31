package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.expression.Template;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.workflow.Program.Instruction;
import com.nexoai.ontology.core.workflow.WorkflowRun.Status;
import com.nexoai.ontology.core.workflow.WorkflowRun.StepResult;
import com.nexoai.ontology.core.workflow.steps.WaitStep;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Executes runs, step by step. After each step the progress is stored, so a run continues where it
 * stopped, on any instance. A step that was interrupted by a crash is executed again.
 */
@Component
@Slf4j
class WorkflowEngine implements JobHandler {

    static final String JOB = "WORKFLOW";
    static final int MAX_DEPTH = 5;
    private static final int TIMEOUT_SECONDS = 30;
    /** Then the rest continues as a new job, long before the lease of this one ends. */
    private static final Duration SLICE = Duration.ofMinutes(5);
    private static final int MAX_OUTPUT = 50_000;
    private static final ThreadLocal<Integer> DEPTH = new ThreadLocal<>();

    private final WorkflowStore store;
    private final WorkflowSecrets secrets;
    private final JobQueue jobs;
    private final NotificationService notifications;
    private final MeterRegistry meters;
    private final Clock clock;
    private final Map<String, WorkflowStep> steps;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    WorkflowEngine(WorkflowStore store, WorkflowSecrets secrets, JobQueue jobs, NotificationService notifications, MeterRegistry meters,
                   Clock clock, List<WorkflowStep> steps) {
        this.store = store;
        this.secrets = secrets;
        this.jobs = jobs;
        this.notifications = notifications;
        this.meters = meters;
        this.clock = clock;
        this.steps = steps.stream().collect(Collectors.toMap(WorkflowStep::type, Function.identity()));
    }

    /** Number of workflows that led to what happens in this thread; 0 outside of a workflow. */
    static int currentDepth() {
        Integer depth = DEPTH.get();
        return depth == null ? 0 : depth;
    }

    @Override
    public String type() {
        return JOB;
    }

    @Override
    public void handle(JsonNode payload) {
        store.begin(UUID.fromString(payload.path("runId").asString())).ifPresent(run -> {
            String workflow = store.get(run.workflowId()).name();
            TenantContext.runAs(TenantContext.getTenantId(), "workflow:" + workflow, () -> execute(run, workflow));
        });
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        store.begin(UUID.fromString(payload.path("runId").asString())).ifPresent(run -> finish(run, Status.FAILED, run.results(),
                run.position(), "The run was given up: " + error));
    }

    private void execute(WorkflowRun run, String workflow) {
        Program program = Program.compile(run.steps());
        List<StepResult> results = new ArrayList<>(run.results());
        int position = run.position(), attempt = run.attempt();
        Instant started = clock.instant();
        while (position < program.size()) {
            Instruction in = program.get(position);
            Instant stepStart = clock.instant();
            JsonNode output = null;
            String error = null;
            try {
                output = call(in, new WorkflowStep.Context(run.id(), workflow, document(run, results)), run.depth());
            } catch (WorkflowStep.Failure e) {
                output = e.output();
                error = e.getMessage();
            } catch (OntologyException e) {
                error = e.details().isEmpty() ? e.getMessage() : e.getMessage() + ": " + e.details();
            } catch (TimeoutException e) {
                error = "No result after " + timeout(in) + " seconds";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The server is stopping");   // the job is repeated
            } catch (Exception e) {
                log.error("Step {} of workflow run {} failed", in.name(), run.id(), e);
                error = "Unexpected error in this step; the log of the server has details";
            }
            attempt++;
            if (error != null && attempt < in.step().path("retry").path("attempts").asInt(1)) {
                long pause = in.step().path("retry").path("backoffSeconds").asLong(10) << Math.min(attempt - 1, 10);
                suspend(run, results, position, attempt, Duration.ofSeconds(Math.min(pause, 3600)), in.name() + ": " + error);
                return;
            }
            results.add(new StepResult(in.name(), in.type(), error == null ? "OK" : "FAILED", limited(output), error, attempt,
                    Duration.between(stepStart, clock.instant()).toMillis(), clock.instant()));
            meters.counter("nexo.workflow.steps", "type", in.type(), "outcome", error == null ? "ok" : "failed").increment();
            if (error != null && !in.step().path("continueOnError").asBoolean(false)) {
                finish(run, Status.FAILED, results, position, in.name() + ": " + error);
                return;
            }
            boolean refused = in.type().equals(Program.CONDITION) && error == null && !output.path("matched").asBoolean();
            position = refused ? in.otherwise() : in.next();
            attempt = 0;
            long pause = in.type().equals(WaitStep.TYPE) && error == null ? output.path("seconds").asLong() : 0;
            if (pause > 0 || Duration.between(started, clock.instant()).compareTo(SLICE) > 0) {
                suspend(run, results, position, 0, Duration.ofSeconds(pause), null);
                return;
            }
            if (position < program.size() && !store.save(run.id(), Status.RUNNING, results, position, 0, null, null)) return;   // cancelled
        }
        finish(run, Status.COMPLETED, results, position, null);
    }

    private JsonNode call(Instruction in, WorkflowStep.Context context, int depth) throws Exception {
        WorkflowStep step = steps.get(in.type());
        if (step == null) throw new WorkflowStep.Failure("Steps of type " + in.type() + " no longer exist");
        UUID tenant = TenantContext.getTenantId();
        String actor = TenantContext.getCurrentUser();
        // In a thread of its own, so that a step which hangs can be left behind
        Future<JsonNode> result = executor.submit(() -> {
            DEPTH.set(depth + 1);
            return TenantContext.callAs(tenant, actor, () -> {
                try {
                    return step.execute(rendered(step, in.step(), context), context);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        });
        try {
            return result.get(timeout(in), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        } finally {
            result.cancel(true);
        }
    }

    private ObjectNode rendered(WorkflowStep step, ObjectNode definition, WorkflowStep.Context context) {
        ObjectNode opened = secrets.opened(definition), rendered = JsonNodeFactory.instance.objectNode();
        opened.properties().forEach(field -> {
            boolean untouched = step.formulas().contains(field.getKey()) || field.getKey().equals("then") || field.getKey().equals("else");
            rendered.set(field.getKey(), untouched ? field.getValue() : Template.render(field.getValue(), context.document()));
        });
        return rendered;
    }

    private static int timeout(Instruction in) {
        return in.step().path("timeoutSeconds").asInt(TIMEOUT_SECONDS);
    }

    /** What formulas see: {@code trigger}, {@code steps.<name>} and, for the previous step, {@code last}. */
    private static JsonNode document(WorkflowRun run, List<StepResult> results) {
        ObjectNode document = JsonNodeFactory.instance.objectNode();
        document.set("trigger", run.trigger());
        document.set("triggerData", run.trigger());   // the name in workflows of earlier versions
        ObjectNode outputs = document.putObject("steps");
        for (int i = 0; i < results.size(); i++) {
            JsonNode output = results.get(i).output() == null ? JsonNodeFactory.instance.nullNode() : results.get(i).output();
            outputs.set(results.get(i).step(), output);
            document.set("step_" + i, output);
            document.set("last", output);
        }
        return document;
    }

    private void suspend(WorkflowRun run, List<StepResult> results, int position, int attempt, Duration pause, String error) {
        if (store.save(run.id(), Status.WAITING, results, position, attempt, error, clock.instant().plus(pause))) {
            jobs.enqueue(JOB, null, Map.of("runId", run.id()), pause);
        }
    }

    private void finish(WorkflowRun run, Status status, List<StepResult> results, int position, String error) {
        if (!store.save(run.id(), status, results, position, 0, error, null)) return;
        meters.counter("nexo.workflow.runs", "status", status.name()).increment();
        if (status != Status.FAILED) return;
        Workflow workflow = store.get(run.workflowId());
        notifications.notifyHolders(Permission.WORKFLOWS_MANAGE, null, EventType.WORKFLOW_FAILED, Map.of("workflow", workflow.name(),
                "error", String.valueOf(error)), "/workflows/" + workflow.id() + "/runs/" + run.id(), "workflow:" + workflow.id());
    }

    private static JsonNode limited(JsonNode output) {
        if (output == null || output.toString().length() <= MAX_OUTPUT) return output;
        return JsonNodeFactory.instance.stringNode(output.toString().substring(0, MAX_OUTPUT) + "…");
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}
