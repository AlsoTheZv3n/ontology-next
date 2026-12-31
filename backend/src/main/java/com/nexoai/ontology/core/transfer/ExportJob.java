package com.nexoai.ontology.core.transfer;

import com.nexoai.ontology.core.access.Access;
import com.nexoai.ontology.core.access.AccessChannel;
import com.nexoai.ontology.core.access.AccessLog;
import com.nexoai.ontology.core.access.AccessPolicy;
import com.nexoai.ontology.core.domain.Sensitivity;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.files.FileStorage;
import com.nexoai.ontology.core.jobs.JobHandler;
import com.nexoai.ontology.core.schema.SchemaBundleService;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.transfer.Transfer.Part;
import com.nexoai.ontology.core.transfer.Transfer.Status;
import com.nexoai.ontology.core.vault.FieldVault;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes the data of a tenant to a ZIP file with one JSON document per line, see docs/export.md. All parts
 * show the same moment. Rows go from the database to the file without being collected in memory.
 */
@Component
class ExportJob implements JobHandler {

    static final String TYPE = "EXPORT", FORMAT = "nexo-export";
    private static final int REPORT_EVERY = 5_000;

    /** One JSON document per row; the database builds it, so numbers and dates arrive as they are stored. */
    private static final Map<Part, String> QUERIES = new LinkedHashMap<>();

    static {
        QUERIES.put(Part.OBJECTS, """
                SELECT jsonb_build_object('id', o.id, 'type', t.api_name, 'properties', o.properties, 'version', o.version,
                       'createdAt', o.created_at, 'updatedAt', o.updated_at,
                       'sources', (SELECT jsonb_agg(jsonb_build_object('dataSource', d.api_name, 'externalId', COALESCE(s.external_ref, s.external_id)))
                                     FROM object_sources s LEFT JOIN data_source_definitions d ON d.id = s.data_source_id WHERE s.object_id = o.id))
                  FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id WHERE o.deleted_at IS NULL {rows} ORDER BY o.created_at, o.id
                """);
        QUERIES.put(Part.LINKS, """
                SELECT jsonb_build_object('type', t.api_name, 'sourceId', l.source_id, 'targetId', l.target_id, 'properties', l.properties, 'createdAt', l.created_at)
                  FROM object_links l JOIN link_types t ON t.id = l.link_type_id WHERE {l.source_id} AND {l.target_id} ORDER BY l.created_at, l.id
                """);
        QUERIES.put(Part.OBSERVATIONS, """
                SELECT jsonb_strip_nulls(jsonb_build_object('objectId', v.object_id, 'objectType', t.api_name, 'metric', m.api_name, 'class', NULLIF(m.sensitivity, 'NONE'), 'start', v.starts_at, 'end', v.ends_at, 'value', v.value,
                       'unit', v.unit, 'currency', v.currency, 'reference', v.reference, 'dataSource', d.api_name, 'knownFrom', v.known_from,
                       'supersededAt', v.superseded_at, 'fetchedAt', v.fetched_at))
                  FROM observations v JOIN ontology_objects o ON o.id = v.object_id AND o.deleted_at IS NULL
                  JOIN object_types t ON t.id = o.object_type_id JOIN metrics m ON m.id = v.metric_id LEFT JOIN data_source_definitions d ON d.id = v.data_source_id WHERE TRUE {rows}
                """);
        QUERIES.put(Part.HISTORY, """
                SELECT jsonb_build_object('objectId', h.object_id, 'version', h.object_version, 'operation', h.operation, 'properties', h.properties,
                       'from', h.valid_from, 'to', h.valid_to, 'source', h.change_source, 'changedBy', h.changed_by, 'objectType', (SELECT t.api_name FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id WHERE o.id = h.object_id))
                  FROM object_history h WHERE {h.object_id} ORDER BY h.object_id, h.object_version
                """);
        QUERIES.put(Part.LINEAGE, """
                SELECT jsonb_build_object('objectId', p.object_id, 'property', p.property_name, 'oldValue', p.old_value, 'newValue', p.new_value,
                       'sourceType', p.source_type, 'source', p.source_name, 'changedBy', p.changed_by, 'changedAt', p.changed_at, 'objectType', (SELECT t.api_name FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id WHERE o.id = p.object_id))
                  FROM property_lineage p WHERE {p.object_id} ORDER BY p.changed_at, p.id
                """);
        QUERIES.put(Part.COMMENTS, """
                SELECT jsonb_build_object('objectId', c.object_id, 'author', c.author, 'content', c.content, 'createdAt', c.created_at, 'objectType', (SELECT t.api_name FROM ontology_objects o JOIN object_types t ON t.id = o.object_type_id WHERE o.id = c.object_id))
                  FROM object_comments c WHERE {c.object_id} ORDER BY c.created_at, c.id
                """);
        QUERIES.put(Part.ACTIONS, """
                SELECT jsonb_build_object('id', a.id, 'action', t.api_name, 'objectId', a.object_id, 'status', a.status, 'params', a.params,
                       'performedBy', a.performed_by, 'performedAt', a.performed_at, 'decidedBy', a.decided_by, 'decidedAt', a.decided_at, 'objectType', y.api_name)
                  FROM action_log a JOIN action_types t ON t.id = a.action_type_id JOIN object_types y ON y.id = t.target_object_type_id WHERE (a.object_id IS NULL OR {a.object_id}) ORDER BY a.performed_at, a.id
                """);
    }

    private final TransferStore store;
    private final FileStorage files;
    private final SchemaBundleService schema;
    private final FieldVault vault;
    private final SchemaCatalog types;
    private final AccessLog log;
    private final AccessPolicy policy;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate snapshot;
    private final Duration retention;

    ExportJob(TransferStore store, FileStorage files, SchemaBundleService schema, FieldVault vault, SchemaCatalog types, AccessLog log, AccessPolicy policy, ObjectMapper mapper, DataSource dataSource,
              PlatformTransactionManager transactions, @Value("${nexo.export.retention:7d}") Duration retention) {
        this.store = store;
        this.files = files;
        this.schema = schema;
        this.vault = vault;
        this.types = types;
        this.log = log;
        this.policy = policy;
        this.mapper = mapper;
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setFetchSize(500);   // inside a transaction, the driver then reads in portions
        this.snapshot = new TransactionTemplate(transactions);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.retention = retention;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int maxAttempts() {
        return 2;
    }

    @Override
    public void handle(JsonNode payload) {
        UUID id = UUID.fromString(payload.path("transferId").asString());
        Transfer transfer = store.get(id);
        store.start(id);
        String name = "export-" + Instant.now().toString().substring(0, 10) + ".zip";
        var file = snapshot.execute(status ->
                files.create(FileStorage.Purpose.EXPORT, name, "application/zip", retention, out -> write(transfer, out)));
        // Not in the same transaction: it does not see the progress that was stored meanwhile and could not change the row
        TenantContext.runAs(TenantContext.getTenantId(), transfer.createdBy(), () -> AccessChannel.asExport(() -> log.types(policy.of(transfer.createdBy()), "export", types.types().stream().map(TypeDefinition::id).toList(),
                store.get(id).progress().values().stream().mapToLong(Integer::longValue).sum(), transfer.parts().toString())));
        store.finish(id, Status.COMPLETED, file.id(), null);
    }

    @Override
    public void givenUp(JsonNode payload, String error) {
        store.finish(UUID.fromString(payload.path("transferId").asString()), Status.FAILED, null, error);
    }

    /** Replaces the places for the rows that the person may see: {@code {rows}} for the alias o, {@code {column}} for the id of an object. */
    private static String visible(String sql, Access access) {
        return sql.replace("{rows}", access.rows()).replaceAll("\\{([a-z_.]+)}", access.full() ? "TRUE"
                : "$1 IN (SELECT o.id FROM ontology_objects o WHERE TRUE" + Matcher.quoteReplacement(access.rows()) + ")");
    }

    /** Only rows with an encrypted value, or for a person with restrictions, are parsed; the others stay as the database wrote them. Null for a row that must not be shown. */
    private String readable(Part part, String row, Access access, Map<String, UUID> typeIds) {
        if (access.full() && !vault.mayHoldSealed(row)) return row;
        ObjectNode document = (ObjectNode) mapper.readTree(row);
        for (String field : List.of("properties", "params")) {
            if (document.path(field).isObject()) document.set(field, vault.open(document.get(field)));
        }
        for (JsonNode source : document.path("sources")) ((ObjectNode) source).put("externalId", vault.openText(source.path("externalId").asString(null)));
        if (access.full() || part == Part.LINKS) return document.toString();

        UUID type = typeIds.get(document.path(part == Part.OBJECTS ? "type" : "objectType").asString(""));
        if (type == null || !access.sees(type)) return null;
        boolean names = access.sees(type, Sensitivity.IDENTIFYING);
        switch (part) {
            case OBJECTS -> {
                document.set("properties", access.show(type, document.path("properties")));
                if (!names) document.remove("sources");   // ids at the source can be the number of a patient
            }
            case HISTORY -> document.set("properties", access.show(type, document.path("properties")));
            case ACTIONS -> document.set("params", access.show(type, document.path("params")));
            case LINEAGE -> {
                if (!access.showsProperty(type, document.path("property").asString(""))) return null;
            }
            case OBSERVATIONS -> {
                if (!access.sees(type, Sensitivity.valueOf(document.path("class").asString("NONE")))) return null;
            }
            case COMMENTS -> {
                if (!names || !access.sees(type, Sensitivity.CLINICAL)) return null;
            }
            default -> { }
        }
        return document.toString();
    }

    private void write(Transfer transfer, OutputStream out) throws IOException {
        Map<String, Integer> progress = new LinkedHashMap<>();
        Access access = policy.of(transfer.createdBy());
        if (!access.mayExport()) throw new OntologyException(ErrorCode.FORBIDDEN, "The data profile of " + transfer.createdBy() + " does not allow exports");
        Map<String, UUID> typeIds = types.types().stream().collect(Collectors.toMap(TypeDefinition::name, TypeDefinition::id));
        ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8);
        zip.putNextEntry(new ZipEntry("manifest.json"));
        zip.write(mapper.writeValueAsBytes(Map.of("format", FORMAT, "version", 1, "createdAt", Instant.now().toString(), "parts", transfer.parts())));
        zip.closeEntry();
        zip.putNextEntry(new ZipEntry("schema.json"));
        zip.write(mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(schema.export()));
        zip.closeEntry();
        for (Part part : QUERIES.keySet()) {
            if (!transfer.parts().contains(part)) continue;
            String name = part.name().toLowerCase();
            zip.putNextEntry(new ZipEntry(name + ".jsonl"));
            int[] count = {0};
            jdbc.query(visible(QUERIES.get(part), access), rs -> {
                try {
                    String row = readable(part, rs.getString(1), access, typeIds);
                    if (row == null) return;
                    zip.write(row.getBytes(StandardCharsets.UTF_8));
                    zip.write('\n');
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                if (++count[0] % REPORT_EVERY == 0) {
                    progress.put(name, count[0]);
                    store.progress(transfer.id(), progress);
                }
            });
            progress.put(name, count[0]);
            store.progress(transfer.id(), progress);
            zip.closeEntry();
        }
        zip.finish();
    }
}
