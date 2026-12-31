package com.nexoai.ontology.core.workflow;

import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.expression.Expression;
import com.nexoai.ontology.core.expression.ExpressionException;
import com.nexoai.ontology.core.object.ChangeListener;
import com.nexoai.ontology.core.tenant.SystemWork;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import com.nexoai.ontology.core.workflow.WorkflowStore.NewRun;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Starts workflows because of a change or the time. The run is written in the transaction of the change,
 * so it exists if and only if the change does, and it starts after the commit.
 */
@Component
@RequiredArgsConstructor
class WorkflowTriggers implements ChangeListener {

    private final WorkflowStore store;
    private final FieldVault vault;
    private final SystemWork systemWork;
    private final PlatformTransactionManager transactions;
    private final Clock clock;

    @Override
    public void objectsChanged(List<ObjectChange> changes) {
        List<Workflow> workflows = store.activeFor(changes.stream().map(c -> "OBJECT_" + c.operation()).distinct().toList());
        if (workflows.isEmpty()) return;
        List<NewRun> runs = new ArrayList<>();
        Map<UUID, FieldVault.Sealer> sealers = new HashMap<>();
        for (ObjectChange change : changes) {
            ObjectNode data = null;
            for (Workflow workflow : workflows) {
                Trigger trigger = workflow.trigger();
                if (!trigger.type().name().equals("OBJECT_" + change.operation())
                        || !change.subject().getObjectTypeName().equals(trigger.objectType())) continue;
                if (trigger.properties() != null && !trigger.properties().isEmpty() && change.operation() == Operation.UPDATED
                        && change.properties().stream().noneMatch(trigger.properties()::contains)) continue;
                if (data == null) data = describe(change, sealers.computeIfAbsent(change.subject().getObjectTypeId(), vault::sealer));
                add(runs, workflow, data);
            }
        }
        if (!runs.isEmpty()) store.start(runs);
    }

    @Override
    public void linksChanged(List<LinkChange> changes) {
        List<Workflow> workflows = store.activeFor(changes.stream().map(c -> c.created() ? "LINK_CREATED" : "LINK_DELETED").distinct().toList());
        if (workflows.isEmpty()) return;
        List<NewRun> runs = new ArrayList<>();
        for (LinkChange change : changes) {
            for (Workflow workflow : workflows) {
                boolean onCreation = workflow.trigger().type() == Trigger.Type.LINK_CREATED;
                if (onCreation != change.created() || !change.linkType().equals(workflow.trigger().linkType())) continue;
                ObjectNode data = JsonNodeFactory.instance.objectNode();
                data.put("event", workflow.trigger().type().name()).put("id", change.sourceId().toString());
                data.putObject("link").put("id", change.linkId().toString()).put("type", change.linkType())
                        .put("sourceId", change.sourceId().toString()).put("targetId", change.targetId().toString());
                add(runs, workflow, data);
            }
        }
        if (!runs.isEmpty()) store.start(runs);
    }

    private static void add(List<NewRun> runs, Workflow workflow, ObjectNode data) {
        int depth = WorkflowEngine.currentDepth();
        String error = null;
        try {
            if (workflow.trigger().condition() != null) {
                ObjectNode document = JsonNodeFactory.instance.objectNode();
                document.set("trigger", data);
                document.set("object", data.path("object"));
                if (!Expression.parse(workflow.trigger().condition()).test(document)) return;
            }
            if (depth > WorkflowEngine.MAX_DEPTH) {
                error = "Workflows started each other " + depth + " times in a row. This run was not started, to end the chain.";
            }
        } catch (ExpressionException e) {
            error = "The condition of the trigger could not be evaluated: " + e.getMessage();
        }
        runs.add(new NewRun(workflow, data, depth, error));
    }

    /** Workflows send messages and call other systems, so they do not learn whom an object is about. */
    private static ObjectNode describe(ObjectChange change, FieldVault.Sealer sealer) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        OntologyObject subject = change.subject();
        data.put("event", "OBJECT_" + change.operation()).put("id", subject.getId().toString());
        data.putObject("object").put("id", subject.getId().toString()).put("type", subject.getObjectTypeName())
                .put("version", subject.getVersion()).set("properties", sealer.anonymous(subject.getProperties()));
        if (change.operation() == Operation.UPDATED) {
            data.set("before", sealer.anonymous(change.before().getProperties()));
            var changed = data.putArray("changed");
            change.properties().forEach(changed::add);
        }
        return data;
    }

    @Scheduled(fixedDelayString = "${nexo.workflow.poll-interval:5s}")
    void startScheduled() {
        Instant now = clock.instant();
        for (SystemWork.Item due : systemWork.dueWorkflows(now, 100)) {
            TenantContext.runAs(due.tenantId(), "system:schedule", () -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                Workflow workflow = store.get(due.id());
                Instant planned = workflow.nextRunAt();
                // Runs that were missed while the server was down are made up for once
                if (planned == null || !store.moveSchedule(workflow, WorkflowService.next(workflow.trigger().cron(), now))) return;
                ObjectNode data = JsonNodeFactory.instance.objectNode().put("event", "SCHEDULE").put("time", planned.toString());
                store.start(List.of(new NewRun(workflow, data, 0, null)));
            }));
        }
    }
}
