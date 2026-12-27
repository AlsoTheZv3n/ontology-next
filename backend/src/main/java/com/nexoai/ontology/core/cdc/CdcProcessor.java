package com.nexoai.ontology.core.cdc;

import com.nexoai.ontology.core.connector.ConnectorConfig;
import com.nexoai.ontology.core.connector.DataSource;
import com.nexoai.ontology.core.connector.DataSourceStore;
import com.nexoai.ontology.core.connector.LinkMapping;
import com.nexoai.ontology.core.connector.RecordWriter;
import com.nexoai.ontology.core.connector.SourceRow;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/** Applies change events to the objects of the current tenant, in their order. */
@Component
@RequiredArgsConstructor
public class CdcProcessor {

    /** Debezium's stand-in for a large value that did not change and that the database therefore did not log. */
    private static final String UNAVAILABLE = "__debezium_unavailable_value";

    private final DataSourceStore sources;
    private final RecordWriter records;
    private final ObjectWriter objects;
    private final SchemaCatalog schema;
    private final MeterRegistry meters;

    /** Consecutive rows of one source, written together. */
    private static final class Batch {
        DataSource source;
        final List<CdcEvent> events = new ArrayList<>();
        final List<SourceRow> rows = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
    }

    /** @param failed receives each event that could not be applied, with the reason */
    public void apply(List<CdcEvent> events, BiConsumer<CdcEvent, String> failed) {
        Map<String, Optional<DataSource>> known = new HashMap<>();
        Batch batch = new Batch();
        for (CdcEvent event : events) {
            DataSource source = known.computeIfAbsent(event.table(), this::source).orElse(null);
            if (source == null) {
                failed.accept(event, "No active data source for the table " + event.table());
                continue;
            }
            try {
                List<String> idColumns = new ConnectorConfig(source.config()).names("idColumn");
                SourceRow row = switch (event.operation()) {
                    case "c", "r", "u" -> SourceRow.of(complete(event, source), idColumns);
                    case "d" -> SourceRow.of(required(event.before(), "before"), idColumns);
                    default -> throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Events of type " + event.operation() + " are not supported");
                };
                if (row.externalId() == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The event has no value for " + idColumns);
                boolean fits = !event.deletion() && (batch.source == null || batch.source.id().equals(source.id())) && !batch.ids.contains(row.externalId());
                if (!fits) flush(batch, failed);
                if (event.deletion()) {
                    objects.deleteFromSource(source.id(), source.objectTypeId(), row.externalId(), origin(source, event));
                } else {
                    batch.source = source;
                    batch.events.add(event);
                    batch.rows.add(row);
                    batch.ids.add(row.externalId());
                }
                count(event, "applied");
            } catch (OntologyException e) {
                flush(batch, failed);
                count(event, "failed");
                failed.accept(event, e.getMessage());
            }
        }
        flush(batch, failed);
    }

    private void flush(Batch batch, BiConsumer<CdcEvent, String> failed) {
        if (batch.rows.isEmpty()) return;
        var outcome = records.write(batch.source, batch.rows, null, origin(batch.source, batch.events.getFirst()));
        for (var rejected : outcome.rejected()) {
            CdcEvent event = batch.events.get(batch.rows.indexOf(rejected.row()));
            failed.accept(event, rejected.reasons().stream().map(v -> (v.field() + " " + v.message()).trim()).collect(Collectors.joining("; ")));
        }
        batch.source = null;
        batch.events.clear();
        batch.rows.clear();
        batch.ids.clear();
    }

    private Optional<DataSource> source(String table) {
        return sources.byTable(table).or(() -> table.startsWith("public.") ? sources.byTable(table.substring(7)) : Optional.empty());
    }

    private ObjectNode complete(CdcEvent event, DataSource source) {
        ObjectNode after = required(event.after(), "after").deepCopy();
        TypeDefinition type = schema.type(source.objectTypeId());
        for (String column : Set.copyOf(after.propertyNames())) {
            if (!UNAVAILABLE.equals(after.get(column).asString(""))) continue;
            JsonNode before = event.before() == null ? null : event.before().get(column);
            boolean used = type.property(column).isPresent() || source.columnMapping().containsKey(column)
                    || source.linkMappings().stream().map(LinkMapping::field).anyMatch(column::equals);
            if (before != null && !UNAVAILABLE.equals(before.asString(""))) after.set(column, before);
            else if (!used) after.remove(column);
            else throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The event lacks the large value of column " + column
                        + ". Run ALTER TABLE " + event.table() + " REPLICA IDENTITY FULL at the source.");
        }
        return after;
    }

    private static ObjectNode required(ObjectNode row, String part) {
        if (row == null) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The event has no " + part);
        return row;
    }

    private static ChangeSource origin(DataSource source, CdcEvent event) {
        return ChangeSource.cdc(source.id(), event.table());
    }

    private void count(CdcEvent event, String outcome) {
        meters.counter("nexo.cdc.events", "operation", event.operation(), "outcome", outcome).increment();
        if (event.timestamp() > 0) {
            meters.timer("nexo.cdc.lag").record(Duration.ofMillis(Math.max(0, System.currentTimeMillis() - event.timestamp())));
        }
    }
}
