package com.nexoai.ontology.core.cdc;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.json.StorableJson;
import com.nexoai.ontology.core.vault.FieldVault;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Change events of a tenant that could not be applied. */
@Service
@RequiredArgsConstructor
public class DeadLetters {

    public record DeadLetter(UUID id, String recordId, JsonNode event, String error, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final FieldVault vault;
    private final CdcProcessor processor;

    void add(String stream, String recordId, JsonNode event, String error) {
        jdbc.update("INSERT INTO cdc_dead_letter_queue (stream_key, record_id, event_data, error_message) VALUES (?, ?, ?::jsonb, left(?, 2000))",
                stream, recordId, vault.sealDocument(StorableJson.clean(event)).toString(), StorableJson.clean(error));
    }

    public List<DeadLetter> list(int limit) {
        return jdbc.query("SELECT * FROM cdc_dead_letter_queue ORDER BY created_at DESC LIMIT ?", (rs, i) ->
                new DeadLetter(rs.getObject("id", UUID.class), rs.getString("record_id"), vault.openDocument(rs.getString("event_data")),
                        rs.getString("error_message"), rs.getObject("created_at", OffsetDateTime.class).toInstant()), Math.clamp(limit, 1, 500));
    }

    /** Applies the event again. It must not be older than changes that arrived since, so the caller decides. */
    public void replay(UUID id) {
        String data = jdbc.queryForList("SELECT event_data FROM cdc_dead_letter_queue WHERE id = ?", String.class, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("Event", id));
        CdcEvent event;
        try {
            event = CdcEvent.parse(vault.openDocument(data));
        } catch (IllegalArgumentException e) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, e.getMessage());
        }
        processor.apply(List.of(event), (failed, reason) -> {
            jdbc.update("UPDATE cdc_dead_letter_queue SET error_message = left(?, 2000), retry_count = retry_count + 1 WHERE id = ?", reason, id);
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, reason);
        });
        discard(id);
    }

    public void discard(UUID id) {
        if (jdbc.update("DELETE FROM cdc_dead_letter_queue WHERE id = ?", id) == 0) throw OntologyException.notFound("Event", id);
    }
}
