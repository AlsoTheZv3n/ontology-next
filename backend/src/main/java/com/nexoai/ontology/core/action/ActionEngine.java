package com.nexoai.ontology.core.action;

import com.nexoai.ontology.core.action.ActionRecord.Status;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.PropertyValidator;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.security.CurrentUser;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runs actions. An action either executes at once or waits for a decision:
 *
 * <pre>
 * execute ──────────────► EXECUTED | FAILED
 *    └► PENDING_APPROVAL ─► APPROVED ─► EXECUTED | FAILED
 *                        └► REJECTED
 * </pre>
 *
 * Every attempt is in the action log. Side effects are enqueued with the change and run after commit.
 */
@Service
public class ActionEngine {

    private final ActionStore store;
    private final SchemaCatalog schema;
    private final ObjectStore objects;
    private final ObjectWriter writer;
    private final SideEffectJob sideEffects;
    private final JobQueue jobs;
    private final NotificationService notifications;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;

    ActionEngine(ActionStore store, SchemaCatalog schema, ObjectStore objects, ObjectWriter writer,
                 SideEffectJob sideEffects, JobQueue jobs, NotificationService notifications, ObjectMapper mapper, PlatformTransactionManager transactions) {
        this.store = store;
        this.schema = schema;
        this.objects = objects;
        this.writer = writer;
        this.sideEffects = sideEffects;
        this.jobs = jobs;
        this.notifications = notifications;
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** What a caller wants to define. */
    public record Definition(String name, String displayName, String description, String targetType,
                             ActionType.Operation operation, boolean requiresApproval, boolean allowSelfApproval,
                             List<ActionType.Rule> validationRules, List<ActionType.SideEffectConfig> sideEffects) {}

    @Transactional
    public ActionType register(Definition d) {
        if (store.type(d.name()).isPresent()) {
            throw new OntologyException(ErrorCode.CONFLICT, "ActionType already exists: " + d.name());
        }
        TypeDefinition target = schema.type(d.targetType());
        List<ActionType.Rule> rules = d.validationRules() == null ? List.of() : d.validationRules();
        List<ActionType.SideEffectConfig> effects = d.sideEffects() == null ? List.of() : d.sideEffects();
        for (ActionType.Rule rule : rules) {
            target.requireProperty(rule.property());
            String problem = RuleChecker.problem(rule);
            if (problem != null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, problem);
        }
        for (ActionType.SideEffectConfig effect : effects) {
            try {
                sideEffects.find(effect.type()).validate(effect.config());
            } catch (IllegalArgumentException e) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, e.getMessage());
            }
        }
        ActionType type = new ActionType(UUID.randomUUID(), d.name(), d.displayName(), d.description(), target.id(),
                target.name(), d.operation() == null ? ActionType.Operation.UPDATE : d.operation(), d.requiresApproval(),
                d.allowSelfApproval(), rules, effects, Instant.now());
        store.insertType(type);
        return type;
    }

    @Transactional(readOnly = true)
    public List<ActionType> types(String targetType) {
        return store.types(targetType);
    }

    /** The object type that an action changes. */
    @Transactional(readOnly = true)
    public String targetOf(String actionType) {
        return type(actionType).targetType();
    }

    @Transactional(readOnly = true)
    public List<ActionRecord> log(UUID objectId, int limit) {
        return store.records(objectId, Math.clamp(limit, 1, 200));
    }

    @Transactional(readOnly = true)
    public List<ActionRecord> pending(UUID sessionId, int limit) {
        return store.pending(sessionId, Math.clamp(limit, 1, 200));
    }

    /** Executes the action, or records it for approval if its type demands one. */
    public ActionResult execute(String actionType, UUID objectId, JsonNode params) {
        ActionType type = type(actionType);
        return type.requiresApproval() ? propose(type, objectId, params, null, null)
                : run(type, newRecord(type, objectId, params, null, null, null), false);
    }

    /** Records an action that somebody else came up with, such as the agent, for a person to decide. */
    public ActionRecord propose(String actionType, UUID objectId, JsonNode params, UUID sessionId, String reasoning) {
        return store.record(propose(type(actionType), objectId, params, sessionId, reasoning).recordId());
    }

    private ActionResult propose(ActionType type, UUID objectId, JsonNode params, UUID sessionId, String reasoning) {
        OntologyObject object = target(type, objectId);
        requireRules(type, params);
        JsonNode after = preview(type, object, params);
        ActionRecord record = newRecord(type, object == null ? null : object.getId(), params, sessionId, reasoning, object);
        record = new ActionRecord(record.id(), record.actionTypeId(), record.actionType(), record.objectId(),
                Status.PENDING_APPROVAL, record.performedBy(), record.performedAt(), record.params(), record.beforeState(),
                after, record.objectVersion(), sessionId, reasoning, null, null, null, null);
        ActionRecord pending = record;
        transaction.executeWithoutResult(status -> {
            store.insert(pending);
            notifications.notifyHolders(Permission.ACTIONS_APPROVE, type.allowSelfApproval() ? null : pending.performedBy(), EventType.APPROVAL_PENDING,
                    Map.of("action", type.displayName(), "requester", pending.performedBy()), "/actions/" + pending.id(), null);
        });
        return new ActionResult(Status.PENDING_APPROVAL, record.objectId(), "The action waits for approval", record.id());
    }

    /**
     * Approves or rejects a pending action. Approving executes it, provided the object is still the
     * one that was reviewed.
     *
     * @param sessionId if given, the action has to belong to this agent session
     */
    public ActionResult decide(UUID recordId, boolean approve, String comment, UUID sessionId) {
        ActionRecord record = store.record(recordId);
        ActionType type = store.type(record.actionTypeId());
        if (sessionId != null && !sessionId.equals(record.sessionId())) throw OntologyException.notFound("Action", recordId);
        String user = TenantContext.getCurrentUser();
        boolean own = record.performedBy().equals(user);
        // Confirming what the agent proposed to oneself is not an approval by a second person
        if (!own || type.requiresApproval()) CurrentUser.requirePermission(Permission.ACTIONS_APPROVE);
        if (own && approve && type.requiresApproval() && !type.allowSelfApproval()) {
            throw new OntologyException(ErrorCode.FORBIDDEN, "Somebody else has to approve this action");
        }
        if (!approve) {
            settle(recordId, Status.REJECTED, user, comment);
            return new ActionResult(Status.REJECTED, record.objectId(), "The action was rejected", recordId);
        }
        return run(type, record, true, () -> settle(recordId, Status.APPROVED, user, comment));
    }

    private void settle(UUID recordId, Status status, String user, String comment) {
        if (!store.decide(recordId, status, user, comment)) {
            throw new OntologyException(ErrorCode.CONFLICT, "The action has already been decided");
        }
    }

    private ActionResult run(ActionType type, ActionRecord record, boolean exists) {
        return run(type, record, exists, () -> { });
    }

    /**
     * Change, log entry and side effects are one transaction. If the change is refused, the refusal is
     * logged in a second one, because the first is rolled back.
     */
    private ActionResult run(ActionType type, ActionRecord record, boolean exists, Runnable first) {
        Supplier<ActionResult> change = () -> {
            first.run();
            if (!exists) store.insert(record);
            OntologyObject before = target(type, record.objectId());
            requireRules(type, record.params());
            ChangeSource source = ChangeSource.action(record.id(), type.name());
            OntologyObject after = switch (type.operation()) {
                case CREATE -> writer.create(type.targetType(), record.params(), source);
                case UPDATE -> writer.update(before.getId(), record.params(), record.objectVersion(), source);
                case DELETE -> {
                    writer.delete(before.getId(), record.objectVersion(), source);
                    yield null;
                }
            };
            UUID objectId = after != null ? after.getId() : before.getId();
            store.finish(record.id(), Status.EXECUTED, objectId, before == null ? null : before.getProperties(),
                    after == null ? null : after.getProperties(), null);
            for (int i = 0; i < type.sideEffects().size(); i++) {
                jobs.enqueue(SideEffectJob.TYPE, Map.of("recordId", record.id(), "index", i));
            }
            return new ActionResult(Status.EXECUTED, objectId, null, record.id());
        };
        try {
            return transaction.execute(status -> change.get());
        } catch (OntologyException e) {
            boolean settled = exists && store.record(record.id()).status() != Status.PENDING_APPROVAL;
            if (settled) throw e;   // somebody else was faster
            transaction.executeWithoutResult(status -> {
                if (exists) first.run();
                else store.insert(record);
                store.finish(record.id(), Status.FAILED, null, null, null, e.getMessage());
            });
            return new ActionResult(Status.FAILED, record.objectId(), message(e), record.id());
        }
    }

    private static String message(OntologyException e) {
        return e.details().isEmpty() ? e.getMessage() : e.getMessage() + ": " + e.details();
    }

    private ActionType type(String name) {
        return store.type(name).orElseThrow(() -> OntologyException.notFound("ActionType", name));
    }

    /** The object the action applies to; null for an action that creates one. */
    private OntologyObject target(ActionType type, UUID objectId) {
        if (type.operation() == ActionType.Operation.CREATE) {
            if (objectId != null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, type.name() + " creates an object and takes no object id");
            return null;
        }
        if (objectId == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, type.name() + " needs an object id");
        OntologyObject object = objects.get(objectId);
        if (!object.getObjectTypeId().equals(type.targetTypeId())) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, type.name() + " applies to " + type.targetType()
                    + ", but the object is a " + object.getObjectTypeName());
        }
        return object;
    }

    private static void requireRules(ActionType type, JsonNode params) {
        List<String> errors = RuleChecker.check(type.validationRules(), params);
        if (!errors.isEmpty()) throw new OntologyException(ErrorCode.VALIDATION_FAILED, String.join("; ", errors));
    }

    /** The state after the action. Fails early when the parameters do not fit the object type. */
    private JsonNode preview(ActionType type, OntologyObject object, JsonNode params) {
        if (type.operation() == ActionType.Operation.DELETE) return null;
        PropertyValidator.Result result = PropertyValidator.apply(schema.type(type.targetTypeId()),
                object == null ? null : (ObjectNode) object.getProperties(), params, false);
        if (!result.valid()) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The parameters do not fit " + type.targetType(),
                    result.violations(), null);
        }
        if (object != null) ObjectWriter.transition(schema.type(type.targetTypeId()), object.getProperties(), result.properties(), ChangeSource.action(object.getId(), type.name()));
        return result.properties();
    }

    private ActionRecord newRecord(ActionType type, UUID objectId, JsonNode params, UUID sessionId, String reasoning,
                                   OntologyObject object) {
        return new ActionRecord(UUID.randomUUID(), type.id(), type.name(), objectId, Status.APPROVED,
                TenantContext.getCurrentUser(), Instant.now(), params == null ? mapper.createObjectNode() : params,
                object == null ? null : object.getProperties(), null, object == null ? null : object.getVersion(),
                sessionId, reasoning, null, null, null, null);
    }
}
