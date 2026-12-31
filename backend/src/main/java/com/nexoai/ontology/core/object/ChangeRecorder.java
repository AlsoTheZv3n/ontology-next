package com.nexoai.ontology.core.object;

import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Leaves the traces of a change: history, lineage, audit trail, usage and the change event. Runs in
 * the transaction of the change; if one of them cannot be written, the change does not happen.
 */
@Component
@RequiredArgsConstructor
class ChangeRecorder {

    enum Operation { CREATE, UPDATE, DELETE, RESTORE }

    /** {@code before} is null for a new object, {@code after} for a deleted one. */
    record Change(Operation operation, OntologyObject before, OntologyObject after) {
        OntologyObject subject() {
            return after != null ? after : before;
        }
    }

    /** {@code before} and {@code after} are the properties of the link; null if it did not exist, or no longer does. */
    record LinkChange(UUID linkId, String linkType, UUID sourceId, String sourceType, UUID targetId, JsonNode before, JsonNode after) {
        boolean created() {
            return before == null;
        }

        boolean updated() {
            return before != null && after != null;
        }
    }

    private static final String LINEAGE = """
            INSERT INTO property_lineage (object_id, property_name, source_type, source_id, source_name,
                                          old_value, new_value, changed_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String AUDIT = """
            INSERT INTO audit_events (category, event_type, actor, resource_type, resource_id, details)
            VALUES ('DATA', ?, ?, ?, ?, ?::jsonb)
            """;

    private final JdbcTemplate jdbc;
    private final FieldVault vault;
    private final ObjectMapper mapper;
    private final ApplicationEventPublisher events;
    private final List<ChangeListener> listeners;

    void objects(List<Change> changes, ChangeSource source, Instant at) {
        if (changes.isEmpty()) return;
        String actor = TenantContext.getCurrentUser();
        OffsetDateTime now = at.atOffset(ZoneOffset.UTC);
        Map<UUID, FieldVault.Sealer> sealers = new HashMap<>();
        changes.forEach(c -> sealers.computeIfAbsent(c.subject().getObjectTypeId(), vault::sealer));

        UUID[] ids = changes.stream().map(c -> c.subject().getId()).toArray(UUID[]::new);
        jdbc.update("UPDATE object_history SET tx_to = ?, valid_to = ? WHERE object_id = ANY(?) AND tx_to IS NULL",
                now, now, ids);
        jdbc.batchUpdate("""
                INSERT INTO object_history (object_id, schema_version, properties, tx_from, valid_from, operation,
                                            object_version, change_source, changed_by)
                VALUES (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?)
                """, changes.stream().map(c -> new Object[]{c.subject().getId(), c.subject().getSchemaVersion(),
                sealers.get(c.subject().getObjectTypeId()).seal(c.subject().getProperties()).toString(), now, now, c.operation().name(), version(c),
                source.type().name(), actor}).toList());

        List<Object[]> lineage = new ArrayList<>();
        List<Object[]> audit = new ArrayList<>();
        List<ObjectChangeEvent> published = new ArrayList<>();
        List<ChangeListener.ObjectChange> announced = new ArrayList<>();
        Map<Operation, Integer> usage = new LinkedHashMap<>();
        for (Change c : changes) {
            UUID id = c.subject().getId();
            FieldVault.Sealer sealer = sealers.get(c.subject().getObjectTypeId());
            List<String> changed = new ArrayList<>();
            if (c.after() != null) {
                JsonNode before = c.before() == null || c.operation() == Operation.RESTORE ? null : c.before().getProperties();
                for (String name : names(before, c.after().getProperties())) {
                    JsonNode was = before == null ? null : before.get(name), is = c.after().getProperties().get(name);
                    if (Objects.equals(was, is)) continue;
                    changed.add(name);
                    lineage.add(new Object[]{id, name, source.type().name(), source.id(), source.name(),
                            sealer.trace(name, text(was)), sealer.trace(name, text(is)), actor});
                }
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("objectType", c.subject().getObjectTypeName());
            details.put("version", version(c));
            details.put("source", source.type());
            if (!changed.isEmpty()) details.put("properties", changed);
            audit.add(new Object[]{"OBJECT_" + past(c.operation()), actor, "object", id, mapper.writeValueAsString(details)});
            published.add(new ObjectChangeEvent(past(c.operation()), id, c.subject().getObjectTypeName(), at));
            usage.merge(c.operation(), 1, Integer::sum);
            announced.add(new ChangeListener.ObjectChange(switch (c.operation()) {
                case CREATE, RESTORE -> ChangeListener.Operation.CREATED;
                case UPDATE -> ChangeListener.Operation.UPDATED;
                case DELETE -> ChangeListener.Operation.DELETED;
            }, c.before(), c.after(), changed));
        }
        if (!lineage.isEmpty()) jdbc.batchUpdate(LINEAGE, lineage);
        jdbc.batchUpdate(AUDIT, audit);
        usage.forEach((operation, count) -> jdbc.update("INSERT INTO usage_events (event_type, quantity) VALUES (?, ?)",
                "OBJECT_" + past(operation), count));
        listeners.forEach(listener -> listener.objectsChanged(announced));
        events.publishEvent(new ObjectsChanged(TenantContext.getTenantId(), published));
    }

    void links(List<LinkChange> changes, ChangeSource source, Instant at) {
        if (changes.isEmpty()) return;
        String actor = TenantContext.getCurrentUser();
        List<Object[]> lineage = new ArrayList<>();
        List<Object[]> audit = new ArrayList<>();
        List<ObjectChangeEvent> published = new ArrayList<>();
        for (LinkChange c : changes) {
            lineage.add(new Object[]{c.sourceId(), "link:" + c.linkType(), source.type().name(), source.id(), source.name(),
                    text(c.targetId(), c.before()), text(c.targetId(), c.after()), actor});
            audit.add(new Object[]{c.updated() ? "LINK_UPDATED" : c.created() ? "LINK_CREATED" : "LINK_DELETED", actor, "link", c.linkId(),
                    mapper.writeValueAsString(Map.of("linkType", c.linkType(), "sourceId", c.sourceId(),
                            "targetId", c.targetId(), "source", source.type()))});
            published.add(new ObjectChangeEvent(c.after() != null ? "LINKED" : "UNLINKED", c.sourceId(), c.sourceType(), at));
        }
        jdbc.batchUpdate(LINEAGE, lineage);
        jdbc.batchUpdate(AUDIT, audit);
        List<ChangeListener.LinkChange> announced = changes.stream().filter(c -> !c.updated())
                .map(c -> new ChangeListener.LinkChange(c.created(), c.linkId(), c.linkType(), c.sourceId(), c.targetId())).toList();
        if (!announced.isEmpty()) listeners.forEach(listener -> listener.linksChanged(announced));
        events.publishEvent(new ObjectsChanged(TenantContext.getTenantId(), published));
    }

    /** The other end of a link, followed by what the link says. */
    private static String text(UUID target, JsonNode properties) {
        return properties == null ? null : properties.isEmpty() ? target.toString() : target + " " + properties;
    }

    private static long version(Change c) {
        return c.after() != null ? c.after().getVersion() : c.before().getVersion() + 1;
    }

    private static String past(Operation operation) {
        return operation.name() + "D";
    }

    private static TreeSet<String> names(JsonNode a, JsonNode b) {
        TreeSet<String> names = new TreeSet<>(b.propertyNames());
        if (a != null) names.addAll(a.propertyNames());
        return names;
    }

    private static String text(JsonNode value) {
        if (value == null || value.isNull()) return null;
        return value.isValueNode() ? value.asString() : value.toString();
    }
}
