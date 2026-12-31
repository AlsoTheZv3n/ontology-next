package com.nexoai.ontology.core.gdpr;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.cdc.ObjectChangeEvent;
import com.nexoai.ontology.core.crypto.CryptoService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.identity.UserService;
import com.nexoai.ontology.core.object.ObjectsChanged;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.schema.TypeDefinition;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Erases a person from the data of one tenant (GDPR art. 17, Swiss DSG art. 32): objects with their
 * history, lineage and source records, conversations with the agent, comments, notifications and the
 * person's name in all records of who did what. docs/privacy.md lists what is covered and what is not.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class GdprErasureService {

    public enum Mode {
        /** A value has to equal an identifier. */
        EXACT,
        /** A value has to contain an identifier. Can hit other people; look at the preview first. */
        PARTIAL
    }

    /** @param identifiers for example e-mail address, phone number, customer number */
    public record Request(List<String> identifiers, Mode mode, String reason) {}

    /** @param properties names of the properties that are erased */
    public record AffectedObject(UUID id, String objectType, Set<String> properties) {}

    /** @param records number of affected rows outside of objects, by kind */
    public record Report(boolean executed, List<AffectedObject> objects, Map<String, Integer> records) {}

    private record Row(UUID id, UUID typeId, ObjectNode properties) {}

    private static final int PAGE = 500;

    private final FieldVault vault;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final SchemaCatalog schema;
    private final CryptoService crypto;
    private final AuditEventService audit;
    private final UserService users;
    private final ApplicationEventPublisher events;

    /** What an erasure would change. */
    @Transactional(readOnly = true)
    public Report preview(Request request) {
        List<String> identifiers = identifiers(request);
        Redactor redactor = new Redactor(identifiers, request.mode() == Mode.PARTIAL);
        List<AffectedObject> objects = find(identifiers, request.mode()).stream().map(row -> new AffectedObject(row.id(),
                schema.type(row.typeId()).name(), redactor.redact(row.properties()).fields())).toList();
        return new Report(false, objects, Map.of());
    }

    public Report erase(Request request) {
        List<String> identifiers = identifiers(request);
        Redactor redactor = new Redactor(identifiers, request.mode() == Mode.PARTIAL);
        List<AffectedObject> objects = new ArrayList<>();
        Map<String, Integer> records = new LinkedHashMap<>();
        for (Row row : find(identifiers, request.mode())) objects.add(eraseObject(row, redactor));
        eraseTexts(identifiers, records);
        records.put("auditDetails", eraseAuditDetails(identifiers));
        eraseActor(identifiers, records);
        records.values().removeIf(count -> count == 0);

        // Someone who erases themselves is not named in the record of it either
        String actor = TenantContext.getCurrentUser();
        TenantContext.runAs(TenantContext.getTenantId(), identifiers.contains(actor) ? pseudonym(actor) : actor,
                () -> log(request, identifiers, objects.size(), records));
        if (!objects.isEmpty()) {
            events.publishEvent(new ObjectsChanged(TenantContext.getTenantId(), objects.stream()
                    .map(o -> ObjectChangeEvent.of("UPDATED", o.id(), o.objectType())).toList()));
        }
        return new Report(true, objects, records);
    }

    private void log(Request request, List<String> identifiers, int objects, Map<String, Integer> records) {
        jdbc.update("""
                INSERT INTO gdpr_erasure_log (tenant_id, subject_hash, initiated_by, reason, affected_count, status, mode,
                                              outcome, completed_at)
                VALUES (current_tenant_id(), ?, ?, ?, ?, 'COMPLETED', ?, ?::jsonb, now())
                """, crypto.hash(String.join("\n", identifiers)), TenantContext.getCurrentUser(), request.reason(),
                objects, request.mode().name(), mapper.writeValueAsString(records));
        audit.record("PRIVACY", "DATA_ERASED", "tenant", TenantContext.getTenantId(),
                Map.of("objects", objects, "records", records, "mode", request.mode()));
    }

    private String pseudonym(String person) {
        return "erased-" + crypto.hash(person.toLowerCase(Locale.ROOT)).substring(0, 12);
    }

    /** A user erases themselves, including the account. */
    public Report eraseSelf(UUID userId, String email) {
        users.removeAccount(userId);
        return erase(new Request(List.of(email), Mode.EXACT, "self-service"));
    }

    private static List<String> identifiers(Request request) {
        if (request.identifiers() == null || request.identifiers().isEmpty() || request.identifiers().size() > 20) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Give 1 to 20 identifiers");
        }
        Set<String> all = new LinkedHashSet<>();
        for (String identifier : request.identifiers()) {
            String text = identifier == null ? "" : identifier.trim();
            if (text.length() < 5) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "An identifier needs at least 5 characters");
            }
            all.add(text);
            all.add(text.toLowerCase(Locale.ROOT));
        }
        return List.copyOf(all);
    }

    /** Active and deleted objects with values in clear. The exact search uses the index on properties. */
    static final String EXACT_SEARCH = "SELECT id, object_type_id, properties FROM ontology_objects WHERE id IN (SELECT system_objects_matching(CAST(? AS jsonpath[])))";

    private List<Row> find(List<String> identifiers, Mode mode) {
        Map<UUID, Row> found = new LinkedHashMap<>();
        findReadable(identifiers, mode).forEach(row -> found.put(row.id(), row));
        findEncrypted(identifiers, mode).forEach(row -> found.putIfAbsent(row.id(), row));
        return List.copyOf(found.values());
    }

    /** Whole values are found by their hashes. For parts of them, every object of the types that name people has to be opened. */
    private List<Row> findEncrypted(List<String> identifiers, Mode mode) {
        record Identifying(UUID typeId, String property) {}
        List<Identifying> properties = jdbc.query("SELECT object_type_id, api_name FROM property_types WHERE sensitivity = 'IDENTIFYING'",
                (rs, i) -> new Identifying(rs.getObject(1, UUID.class), rs.getString(2)));
        if (properties.isEmpty()) return List.of();
        if (mode == Mode.EXACT) {
            List<Row> found = new ArrayList<>();
            properties.stream().collect(Collectors.groupingBy(Identifying::typeId)).forEach((type, some) -> {
                String[] forms = some.stream().flatMap(p -> identifiers.stream().map(JsonNodeFactory.instance::stringNode).flatMap(i -> vault.containing(type, p.property(), i).stream()))
                        .map(JsonNode::toString).toArray(String[]::new);
                found.addAll(jdbc.query("SELECT id, object_type_id, properties FROM ontology_objects WHERE id IN (SELECT system_objects_containing(?, CAST(? AS jsonb[])))", this::row, type, forms));
            });
            return found;
        }
        Redactor redactor = new Redactor(identifiers, true);
        List<Row> found = new ArrayList<>();
        inPages("SELECT id::text AS row_id, id, object_type_id, properties FROM ontology_objects WHERE object_type_id = ANY(?) AND (?::text IS NULL OR id > ?::uuid) ORDER BY id LIMIT " + PAGE,
                properties.stream().map(Identifying::typeId).distinct().toArray(UUID[]::new), rs -> {
            Row row = row(rs, 0);
            if (!redactor.redact(row.properties()).fields().isEmpty()) found.add(row);
        });
        return found;
    }

    private Row row(ResultSet rs, int index) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("object_type_id", UUID.class), (ObjectNode) vault.read(rs.getString("properties")));
    }

    /** @param sql has the parameters: the first argument, and twice the {@code row_id} of the last row */
    private void inPages(String sql, Object argument, RowCallbackHandler each) {
        String[] last = {null};
        int[] seen = {PAGE};
        while (seen[0] == PAGE) {
            seen[0] = 0;
            jdbc.query(sql, rs -> {
                seen[0]++;
                last[0] = rs.getString("row_id");
                each.processRow(rs);
            }, argument, last[0], last[0]);
        }
    }

    private List<Row> findReadable(List<String> identifiers, Mode mode) {
        String[] patterns = mode == Mode.PARTIAL ? likePatterns(identifiers) : identifiers.stream()
                .map(i -> "$.** ? (@ == " + mapper.writeValueAsString(i) + ")").toArray(String[]::new);
        return jdbc.query(mode == Mode.EXACT ? EXACT_SEARCH
                        : "SELECT id, object_type_id, properties FROM ontology_objects WHERE properties::text ILIKE ANY(?)",
                this::row, (Object) patterns);
    }

    private AffectedObject eraseObject(Row row, Redactor redactor) {
        TypeDefinition type = schema.type(row.typeId());
        Redactor.Result result = redactor.redact(row.properties());
        ObjectNode remaining = fit(type, result.document(), result.fields(), row.id());
        FieldVault.Sealer sealer = vault.sealer(row.typeId());
        jdbc.update("""
                UPDATE ontology_objects SET properties = ?::jsonb, primary_key = ?, blocking_keys = '{}', embedding = NULL,
                       embedded_at = NULL, version = version + 1, updated_at = now() WHERE id = ?
                """, sealer.seal(remaining).toString(), type.primaryKey().map(p -> sealer.key(p.name(), remaining.path(p.name()).asString(null))).orElse(null), row.id());

        redactColumn("object_history", "properties", "object_id = ?", row.id(), redactor, result.fields(), sealer);
        jdbc.update("UPDATE object_history SET object_version = object_version + 1 WHERE object_id = ? AND tx_to IS NULL", row.id());
        redactColumn("object_sources", "properties", "object_id = ?", row.id(), redactor, result.fields(), sealer);
        jdbc.update("UPDATE object_sources SET suppressed = TRUE WHERE object_id = ?", row.id());
        for (String column : List.of("before_state", "after_state", "params")) {
            redactColumn("action_log", column, "object_id = ?", row.id(), redactor, result.fields(), sealer);
        }
        jdbc.update("UPDATE property_lineage SET old_value = NULL, new_value = NULL WHERE object_id = ? AND property_name = ANY(?)",
                row.id(), result.fields().toArray(String[]::new));
        jdbc.update("UPDATE observations SET reference = NULL WHERE object_id = ? AND reference IS NOT NULL", row.id());
        jdbc.update("UPDATE resolution_decisions SET features = '{}', merge_data = NULL WHERE candidate_a_id = ? OR candidate_b_id = ?",
                row.id(), row.id());
        return new AffectedObject(row.id(), type.name(), result.fields());
    }

    /** Erased properties are removed. Required texts keep a placeholder, so that the object stays valid. */
    private static ObjectNode fit(TypeDefinition type, ObjectNode document, Set<String> fields, UUID id) {
        ObjectNode fitted = document.deepCopy();
        for (String field : fields) {
            var property = type.property(field);
            boolean text = fitted.get(field).isString() && fitted.get(field).stringValue().equals(Redactor.ERASED);
            if (!text) continue;   // a list or a document in which something was replaced
            if (property.isPresent() && property.get().primaryKey()) fitted.put(field, Redactor.ERASED + " " + id);
            else if (property.isEmpty() || !property.get().required()) fitted.remove(field);
        }
        return fitted;
    }

    /** Earlier states can contain the person under fields that today's state no longer has. */
    private void redactColumn(String table, String column, String condition, UUID argument, Redactor redactor, Set<String> fields, FieldVault.Sealer sealer) {
        record Document(UUID id, ObjectNode content) {}
        List<Document> documents = jdbc.query("SELECT id, " + column + " FROM " + table + " WHERE " + condition + " AND "
                + column + " IS NOT NULL AND jsonb_typeof(" + column + ") = 'object'", (rs, i) ->
                new Document(rs.getObject(1, UUID.class), (ObjectNode) vault.read(rs.getString(2))), argument);
        jdbc.batchUpdate("UPDATE " + table + " SET " + column + " = ?::jsonb WHERE id = ?", documents.stream().map(d -> {
            ObjectNode redacted = redactor.redact(d.content()).document();
            fields.stream().filter(redacted::has).forEach(f -> redacted.put(f, Redactor.ERASED));
            return new Object[]{sealer.seal(redacted).toString(), d.id()};
        }).toList());
    }

    /** Free text and records of other kinds that mention an identifier anywhere. */
    private void eraseTexts(List<String> identifiers, Map<String, Integer> records) {
        String[] patterns = likePatterns(identifiers);
        records.put("agentMessages", eraseEncrypted(identifiers, "agent_messages", "bigint", List.of("content", "tool_calls"),
                "UPDATE agent_messages SET content = '[erased]', tool_calls = '[]'"));
        records.put("agentPlaceholders", eraseEncrypted(identifiers, "agent_sessions", "uuid", List.of("pseudonyms"), "UPDATE agent_sessions SET pseudonyms = NULL"));
        records.put("agentAuditEntries", eraseEncrypted(identifiers, "agent_audit_log", "uuid", List.of("user_message", "agent_response", "tool_calls"),
                "UPDATE agent_audit_log SET user_message = '[erased]', agent_response = '[erased]', tool_calls = '[]'"));
        records.put("comments", jdbc.update("UPDATE object_comments SET content = '[erased]', mentions = '[]'"
                + " WHERE content ILIKE ANY(?) OR mentions::text ILIKE ANY(?)", patterns, patterns));
        records.put("notifications", jdbc.update("DELETE FROM notifications WHERE user_email ILIKE ANY(?) OR title ILIKE ANY(?)"
                + " OR message ILIKE ANY(?) OR metadata::text ILIKE ANY(?)", patterns, patterns, patterns, patterns));
        String emptied = "UPDATE action_log SET params = '{}', before_state = NULL, after_state = NULL, reasoning = NULL, error_message = NULL, decision_comment = NULL";
        records.put("actions", eraseEncrypted(identifiers, "action_log", "uuid", List.of("params", "before_state", "after_state"), emptied)
                + jdbc.update(emptied + " WHERE params::text ILIKE ANY(?) OR before_state::text ILIKE ANY(?)"
                + " OR after_state::text ILIKE ANY(?) OR reasoning ILIKE ANY(?) OR error_message ILIKE ANY(?) OR decision_comment ILIKE ANY(?)",
                patterns, patterns, patterns, patterns, patterns, patterns));
        records.put("rejectedRecords", eraseEncrypted(identifiers, "rejected_records", "uuid", List.of("record"), "DELETE FROM rejected_records"));
        records.put("failedEvents", eraseEncrypted(identifiers, "cdc_dead_letter_queue", "uuid", List.of("event_data"), "DELETE FROM cdc_dead_letter_queue"));
        records.put("workflowRuns", jdbc.update("UPDATE workflow_runs SET trigger_data = '{}', step_results = '[]'"
                + " WHERE trigger_data::text ILIKE ANY(?) OR step_results::text ILIKE ANY(?)", patterns, patterns));
        records.put("savedSearches", jdbc.update("DELETE FROM saved_searches WHERE query::text ILIKE ANY(?)", (Object) patterns));
        int workflows = 0;
        for (String identifier : identifiers) {
            String json = mapper.writeValueAsString(identifier), regex = json.substring(1, json.length() - 1).replaceAll("([^\\p{L}\\p{N}])", "\\\\$1");
            for (String target : List.of("workflows.steps", "workflows.trigger_config", "workflow_runs.steps")) {
                String table = target.split("\\.")[0], column = target.split("\\.")[1];
                workflows += jdbc.update("UPDATE " + table + " SET " + column + " = regexp_replace(" + column + "::text, ?, ?, 'gi')::jsonb WHERE "
                        + column + "::text ~* ?", regex, pseudonym(identifier), regex);
            }
        }
        records.put("workflowDefinitions", workflows);
        // They show the state before the erasure
        records.put("exportFiles", jdbc.update("DELETE FROM stored_files WHERE purpose = 'EXPORT'"));
    }

    /** What is encrypted as a whole has to be opened to find out whether it mentions an identifier. */
    private int eraseEncrypted(List<String> identifiers, String table, String idType, List<String> columns, String statement) {
        List<String> wanted = identifiers.stream().map(i -> i.toLowerCase(Locale.ROOT)).toList();
        List<Object[]> found = new ArrayList<>();
        inPages("SELECT id::text AS row_id, " + String.join(", ", columns) + " FROM " + table + " WHERE ?::boolean AND (?::text IS NULL OR id > ?::" + idType + ") ORDER BY id LIMIT " + PAGE, true, rs -> {
            for (String column : columns) {
                String text = vault.openAny(rs.getString(column));
                if (text != null && wanted.stream().anyMatch(text.toLowerCase(Locale.ROOT)::contains)) {
                    found.add(new Object[]{rs.getString("row_id")});
                    return;
                }
            }
        });
        jdbc.batchUpdate(statement + " WHERE id = ?::" + idType, found);
        return found.size();
    }

    /** Audit events stay, but their details no longer name the person. */
    private int eraseAuditDetails(List<String> identifiers) {
        record Event(UUID id, ObjectNode details) {}
        Redactor redactor = new Redactor(identifiers, true);
        List<Event> events = jdbc.query("SELECT id, details FROM audit_events WHERE details::text ILIKE ANY(?)", (rs, i) ->
                new Event(rs.getObject(1, UUID.class), (ObjectNode) mapper.readTree(rs.getString(2))), (Object) likePatterns(identifiers));
        jdbc.batchUpdate("UPDATE audit_events SET details = ?::jsonb WHERE id = ?", events.stream()
                .map(e -> new Object[]{redactor.redact(e.details()).document().toString(), e.id()}).toList());
        return events.size();
    }

    private static String[] likePatterns(List<String> identifiers) {
        return identifiers.stream().map(i -> "%" + i.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
                .toArray(String[]::new);
    }

    /** The person as author of changes. The same person gets the same pseudonym everywhere. */
    private void eraseActor(List<String> identifiers, Map<String, Integer> records) {
        int count = 0;
        for (String identifier : identifiers) {
            String pseudonym = pseudonym(identifier);
            for (Column column : authorColumns()) {
                count += jdbc.update("UPDATE " + column.table() + " SET " + column.name() + " = ? WHERE " + column.name() + " = ?", pseudonym, identifier);
            }
            for (String table : List.of("object_watches", "saved_searches", "notification_preferences")) {
                count += jdbc.update("DELETE FROM " + table + " WHERE user_email = ?", identifier);
            }
        }
        records.put("authorship", count);
    }

    private record Column(String table, String name) {}

    /** Every column that names who did something. Taken from the database, so that a new table cannot be forgotten. */
    private List<Column> authorColumns() {
        return jdbc.query("""
                SELECT c.table_name, c.column_name FROM information_schema.columns c
                  JOIN information_schema.columns t ON t.table_schema = c.table_schema AND t.table_name = c.table_name AND t.column_name = 'tenant_id'
                 WHERE c.table_schema = 'public' AND c.data_type = 'character varying'
                   AND (c.column_name LIKE '%\\_by' OR c.column_name IN ('actor', 'author'))
                   -- Who read data about people has to stay known, and the entries are signed
                   AND c.table_name <> 'access_log'
                """, (rs, i) -> new Column(rs.getString(1), rs.getString(2)));
    }
}
