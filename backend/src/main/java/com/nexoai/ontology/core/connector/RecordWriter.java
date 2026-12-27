package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.LinkService;
import com.nexoai.ontology.core.object.LinkService.ExternalRef;
import com.nexoai.ontology.core.object.LinkService.Reference;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.object.ObjectWriter.SourceRecord;
import com.nexoai.ontology.core.object.ObjectWriter.UpsertResult;
import com.nexoai.ontology.core.schema.LinkDefinition;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.schema.Violation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Writes records of a data source as objects and links, a batch per transaction. When a batch fails as
 * a whole, its records are written one by one, so that a single bad record costs only itself.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class RecordWriter {

    public record Outcome(int created, int updated, int unchanged, List<Rejected> rejected) {}

    public record Rejected(SourceRow row, List<Violation> reasons) {}

    private record Link(LinkDefinition type, LinkMapping mapping, boolean incoming, UUID otherSource) {}

    private final RecordMapper records;
    private final ObjectWriter writer;
    private final LinkService links;
    private final SchemaCatalog schema;
    private final DataSourceStore sources;
    private final PlatformTransactionManager transactions;

    /** @param run marks the records as present in this load; may be null */
    public Outcome write(DataSource source, List<SourceRow> rows, UUID run, ChangeSource origin) {
        TypeDefinition type = schema.type(source.objectTypeId());
        List<Rejected> rejected = new ArrayList<>();
        List<SourceRow> usable = new ArrayList<>();
        List<SourceRecord> mapped = new ArrayList<>();
        List<String> present = new ArrayList<>();
        for (SourceRow row : rows) {
            if (row.externalId() == null) {
                rejected.add(new Rejected(row, List.of(new Violation("id", "The record has no id"))));
                continue;
            }
            RecordMapper.Mapped result = records.map(row.fields(), source.columnMapping(), type);
            if (!result.violations().isEmpty()) {
                rejected.add(new Rejected(row, result.violations()));
                present.add(row.externalId());
                continue;
            }
            usable.add(row);
            mapped.add(new SourceRecord(row.externalId(), result.properties()));
        }
        List<Link> linkPlan = plan(source, type);
        int[] counts = new int[3];
        if (!present.isEmpty()) writer.markPresent(source.id(), type.id(), present, run);
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status ->
                    store(source, type, usable, mapped, linkPlan, run, origin, counts, rejected));
        } catch (DataAccessException | OntologyException e) {
            if (e instanceof OntologyException expected && expected.code() == ErrorCode.LIMIT_EXCEEDED) throw expected;
            if (e instanceof DataAccessResourceFailureException) throw e;   // the database is gone, not the record wrong
            if (usable.size() == 1) {
                writer.markPresent(source.id(), type.id(), List.of(usable.getFirst().externalId()), run);
                rejected.add(new Rejected(usable.getFirst(), List.of(new Violation("", reason(e)))));
            } else {
                log.warn("A batch of {} records of data source {} failed and is written record by record: {}", usable.size(), source.id(), e.toString());
                Arrays.fill(counts, 0);
                for (SourceRow row : usable) {
                    Outcome single = write(source, List.of(row), run, origin);
                    counts[0] += single.created();
                    counts[1] += single.updated();
                    counts[2] += single.unchanged();
                    rejected.addAll(single.rejected());
                }
            }
        }
        return new Outcome(counts[0], counts[1], counts[2], rejected);
    }

    private void store(DataSource source, TypeDefinition type, List<SourceRow> rows, List<SourceRecord> mapped, List<Link> plan,
                       UUID run, ChangeSource origin, int[] counts, List<Rejected> rejected) {
        if (mapped.isEmpty()) return;
        UpsertResult result = writer.upsertAll(type, source.id(), mapped, run, true, origin);
        List<Rejected> refused = result.rejected().stream().map(r -> new Rejected(rows.get(r.index()), r.reasons())).toList();
        for (Link link : plan) {
            Map<UUID, List<Reference>> wanted = new LinkedHashMap<>();
            for (int i = 0; i < rows.size(); i++) {
                UUID object = result.ids().get(i);
                if (object != null) wanted.computeIfAbsent(object, k -> new ArrayList<>())
                        .addAll(references(rows.get(i), link));
            }
            links.write(link.type(), link.incoming(), wanted, true, source.id(), origin);
        }
        // Only now: an exception above must leave no trace
        counts[0] = result.created();
        counts[1] = result.updated();
        counts[2] = result.unchanged();
        rejected.addAll(refused);
    }

    private static List<Reference> references(SourceRow row, Link link) {
        JsonNode value = SourceRow.value(row.fields(), link.mapping().field());
        if (value == null || value.isNull()) return List.of();
        List<String> ids = new ArrayList<>();
        if (value.isArray()) value.forEach(v -> ids.add(v.isObject() ? v.path("id").asString("") : v.asString("")));
        else if (link.mapping().separator() == null) ids.add(value.asString(""));
        else ids.addAll(Arrays.asList(value.asString("").split(Pattern.quote(link.mapping().separator()))));
        return ids.stream().map(String::trim).filter(id -> !id.isEmpty()).distinct()
                .map(id -> new Reference(new ExternalRef(link.otherSource(), id))).toList();
    }

    private List<Link> plan(DataSource source, TypeDefinition type) {
        return source.linkMappings().stream().map(mapping -> {
            LinkDefinition link = schema.link(mapping.linkType());
            DataSource other = mapping.dataSource() == null ? source : sources.byName(mapping.dataSource())
                    .orElseThrow(() -> OntologyException.notFound("Data source", mapping.dataSource()));
            return new Link(link, mapping, incoming(link, mapping, type), other.id());
        }).toList();
    }

    /** Whether records of this type are the target of the link. */
    static boolean incoming(LinkDefinition link, LinkMapping mapping, TypeDefinition type) {
        boolean asSource = link.sourceTypeId().equals(type.id()), asTarget = link.targetTypeId().equals(type.id());
        if (asSource && asTarget) return Boolean.TRUE.equals(mapping.incoming());
        if (!asSource && !asTarget) throw ConnectorConfig.invalid("The link type " + link.name() + " does not belong to " + type.name());
        return asTarget;
    }

    private static String reason(RuntimeException e) {
        return e instanceof OntologyException ? e.getMessage() : "The record could not be stored";
    }
}
