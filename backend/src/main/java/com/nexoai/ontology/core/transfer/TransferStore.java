package com.nexoai.ontology.core.transfer;

import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.transfer.Transfer.Kind;
import com.nexoai.ontology.core.transfer.Transfer.Part;
import com.nexoai.ontology.core.transfer.Transfer.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
class TransferStore {

    private static final String SELECT = "SELECT t.*, f.size_bytes FROM data_transfers t LEFT JOIN stored_files f ON f.id = t.file_id ";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate separate;

    TransferStore(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.separate = new TransactionTemplate(transactions);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    UUID create(Kind kind, List<Part> parts, UUID fileId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO data_transfers (id, kind, status, options, file_id, created_by) VALUES (?, ?, 'PENDING', ?::jsonb, ?, ?)",
                id, kind.name(), mapper.writeValueAsString(Map.of("parts", parts)), fileId, TenantContext.getCurrentUser());
        return id;
    }

    Transfer get(UUID id) {
        return jdbc.query(SELECT + "WHERE t.id = ?", this::transfer, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Transfer", id));
    }

    List<Transfer> recent() {
        return jdbc.query(SELECT + "ORDER BY t.created_at DESC LIMIT 100", this::transfer);
    }

    void start(UUID id) {
        jdbc.update("UPDATE data_transfers SET status = 'RUNNING', started_at = now(), progress = '{}' WHERE id = ?", id);
    }

    /** Visible at once, although the export itself is one long transaction. */
    void progress(UUID id, Map<String, Integer> progress) {
        String json = mapper.writeValueAsString(progress);
        separate.executeWithoutResult(status -> jdbc.update("UPDATE data_transfers SET progress = ?::jsonb WHERE id = ?", json, id));
    }

    void finish(UUID id, Status status, UUID fileId, String error) {
        jdbc.update("UPDATE data_transfers SET status = ?, file_id = COALESCE(?, file_id), error_message = left(?, 2000), finished_at = now() WHERE id = ?",
                status.name(), fileId, error, id);
    }

    private Transfer transfer(ResultSet rs, int row) throws SQLException {
        List<Part> parts = mapper.convertValue(mapper.readTree(rs.getString("options")).path("parts"), new TypeReference<>() {});
        long size = rs.getLong("size_bytes");
        return new Transfer(rs.getObject("id", UUID.class), Kind.valueOf(rs.getString("kind")), Status.valueOf(rs.getString("status")),
                parts == null ? List.of() : parts, mapper.readValue(rs.getString("progress"), new TypeReference<>() {}),
                rs.getObject("file_id", UUID.class), rs.wasNull() || rs.getObject("file_id") == null ? null : size, rs.getString("error_message"),
                rs.getString("created_by"), instant(rs, "created_at"), instant(rs, "started_at"), instant(rs, "finished_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
