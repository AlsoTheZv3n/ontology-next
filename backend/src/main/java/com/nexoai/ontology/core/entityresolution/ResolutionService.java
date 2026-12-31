package com.nexoai.ontology.core.entityresolution;

import com.nexoai.ontology.core.audit.AuditEventService;
import com.nexoai.ontology.core.domain.object.OntologyObject;
import com.nexoai.ontology.core.entityresolution.EntityResolutionEngine.Candidate;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.notification.EventType;
import com.nexoai.ontology.core.notification.NotificationService;
import com.nexoai.ontology.core.object.ChangeSource;
import com.nexoai.ontology.core.object.ObjectStore;
import com.nexoai.ontology.core.object.ObjectWriter;
import com.nexoai.ontology.core.schema.SchemaCatalog;
import com.nexoai.ontology.core.security.Permission;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The review queue for possible duplicates. Approving a pair merges it, rejecting keeps both apart
 * for good, and a merge can be undone.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class ResolutionService {

    private static final ChangeSource SOURCE = ChangeSource.system("deduplication");
    private static final int SCAN_CHUNK = 200;

    /** A pair to decide on. */
    public record Pair(UUID id, OntologyObject a, OntologyObject b, String matchType, double confidence,
                       JsonNode features, Instant createdAt) {}

    public record Decision(UUID id, String status, UUID winnerId) {}

    private record Row(UUID id, UUID a, UUID b, String matchType, double confidence, String features, String status,
                       UUID winner, String mergeData, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ObjectStore objects;
    private final ObjectWriter writer;
    private final SchemaCatalog schema;
    private final JobQueue jobs;
    private final AuditEventService audit;
    private final NotificationService notifications;
    private final RelatedObjects related;

    /** Nobody reviews more by hand. Later scans add pairs when others are decided. */
    private static final int MAX_PENDING = 1_000;

    /** Queues a pair for review unless it was already decided. Returns whether there is something new to look at. */
    boolean propose(OntologyObject subject, Candidate candidate) {
        // Stored in a fixed order, so that a pair exists once whichever object was looked at first
        boolean ordered = subject.getId().toString().compareTo(candidate.objectId().toString()) < 0;
        int changed = jdbc.update("""
                INSERT INTO resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type,
                                                  confidence, features)
                SELECT current_tenant_id(), ?, ?, ?, ?, ?, ?::jsonb
                 WHERE (SELECT count(*) FROM (SELECT 1 FROM resolution_decisions WHERE object_type_id = ? AND status = 'PENDING' LIMIT ?) p) < ?
                ON CONFLICT (tenant_id, candidate_a_id, candidate_b_id) DO UPDATE
                   SET confidence = excluded.confidence, match_type = excluded.match_type, features = excluded.features
                 WHERE resolution_decisions.status = 'PENDING'
                """, subject.getObjectTypeId(), ordered ? subject.getId() : candidate.objectId(),
                ordered ? candidate.objectId() : subject.getId(), candidate.matchType().name(), candidate.confidence(),
                mapper.writeValueAsString(candidate.features()), subject.getObjectTypeId(), MAX_PENDING, MAX_PENDING);
        return changed > 0;
    }

    /** One message until someone has read it, however many pairs there are. */
    void announce(String objectType) {
        notifications.notifyHolders(Permission.QUALITY_MANAGE, null, EventType.REVIEW_QUEUE, Map.of("objectType", objectType), "/duplicates", "review:" + objectType);
    }

    /**
     * Merges a pair that the rules of the type consider certain. It can be undone like any other.
     *
     * @return false if a person decided that the two are different, or one of them no longer exists
     */
    boolean merge(OntologyObject subject, Candidate candidate) {
        Map<UUID, OntologyObject> both = objects.byIds(List.of(subject.getId(), candidate.objectId()));
        if (both.size() < 2) return false;
        boolean ordered = subject.getId().toString().compareTo(candidate.objectId().toString()) < 0;
        UUID a = ordered ? subject.getId() : candidate.objectId(), b = ordered ? candidate.objectId() : subject.getId();
        List<UUID> decision = jdbc.queryForList("""
                INSERT INTO resolution_decisions (tenant_id, object_type_id, candidate_a_id, candidate_b_id, match_type, confidence, features)
                VALUES (current_tenant_id(), ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (tenant_id, candidate_a_id, candidate_b_id) DO UPDATE
                   SET confidence = excluded.confidence, match_type = excluded.match_type, features = excluded.features
                 WHERE resolution_decisions.status = 'PENDING'
                RETURNING id
                """, UUID.class, subject.getObjectTypeId(), a, b, candidate.matchType().name(), candidate.confidence(), mapper.writeValueAsString(candidate.features()));
        if (decision.isEmpty()) return false;
        UUID winner = approve(decision.getFirst(), null).winnerId();
        jobs.enqueue(ObjectWriter.RESOLVE_JOB, Map.of("ids", List.of(winner)));
        return true;
    }

    /** Checks all objects of a type in the background. Returns their number. */
    public int scan(String objectType) {
        List<UUID> ids = jdbc.queryForList("SELECT id FROM ontology_objects WHERE object_type_id = ? AND deleted_at IS NULL",
                UUID.class, schema.type(objectType).id());
        for (int i = 0; i < ids.size(); i += SCAN_CHUNK) {
            jobs.enqueue(ObjectWriter.RESOLVE_JOB, Map.of("ids", ids.subList(i, Math.min(ids.size(), i + SCAN_CHUNK))));
        }
        return ids.size();
    }

    @Transactional(readOnly = true)
    public List<Pair> pending(int limit) {
        List<Row> rows = jdbc.query("""
                SELECT d.* FROM resolution_decisions d
                  JOIN ontology_objects a ON a.id = d.candidate_a_id AND a.deleted_at IS NULL
                  JOIN ontology_objects b ON b.id = d.candidate_b_id AND b.deleted_at IS NULL
                 WHERE d.status = 'PENDING' ORDER BY d.confidence DESC, d.created_at LIMIT ?
                """, (rs, i) -> row(rs), Math.clamp(limit, 1, 200));
        Map<UUID, OntologyObject> both = objects.byIds(rows.stream().flatMap(r -> Stream.of(r.a(), r.b())).toList());
        return rows.stream().map(r -> new Pair(r.id(), both.get(r.a()), both.get(r.b()), r.matchType(), r.confidence(),
                mapper.readTree(r.features()), r.createdAt())).toList();
    }

    /** @param winnerId the object that remains; null for the older one */
    public Decision approve(UUID id, UUID winnerId) {
        Row row = locked(id, "PENDING");
        UUID winner = winnerId;
        if (winner == null) {
            winner = objects.get(row.a()).getCreatedAt().isAfter(objects.get(row.b()).getCreatedAt()) ? row.b() : row.a();
        } else if (!winner.equals(row.a()) && !winner.equals(row.b())) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The remaining object has to be one of the two");
        }
        UUID loser = winner.equals(row.a()) ? row.b() : row.a();
        ObjectNode moved = writer.merge(winner, loser, SOURCE);
        settle(id, "APPROVED", winner, moved);
        related.merged(winner);
        audit.record("DATA", "OBJECTS_MERGED", "object", winner, Map.of("merged", loser, "decision", id));
        return new Decision(id, "APPROVED", winner);
    }

    public Decision reject(UUID id) {
        locked(id, "PENDING");
        settle(id, "REJECTED", null, null);
        audit.record("DATA", "DUPLICATE_REJECTED", "resolution", id, Map.of());
        return new Decision(id, "REJECTED", null);
    }

    /** Separates a merged pair again. It counts as rejected afterwards, so it is not proposed anew. */
    public Decision undo(UUID id) {
        Row row = locked(id, "APPROVED");
        UUID loser = row.winner().equals(row.a()) ? row.b() : row.a();
        writer.unmerge(row.winner(), loser, mapper.readTree(row.mergeData()), SOURCE);
        settle(id, "REJECTED", null, null);
        audit.record("DATA", "MERGE_UNDONE", "object", row.winner(), Map.of("restored", loser, "decision", id));
        return new Decision(id, "REJECTED", null);
    }

    private Row locked(UUID id, String status) {
        Row row = jdbc.query("SELECT * FROM resolution_decisions WHERE id = ? FOR UPDATE", (rs, i) -> row(rs), id)
                .stream().findFirst().orElseThrow(() -> OntologyException.notFound("Decision", id));
        if (!row.status().equals(status)) {
            throw new OntologyException(ErrorCode.CONFLICT, "The pair is " + row.status() + ", not " + status);
        }
        return row;
    }

    private void settle(UUID id, String status, UUID winner, ObjectNode moved) {
        jdbc.update("""
                UPDATE resolution_decisions SET status = ?, winner_id = ?, merge_data = ?::jsonb, resolved_at = now(),
                       resolved_by = ? WHERE id = ?
                """, status, winner, moved == null ? null : moved.toString(), TenantContext.getCurrentUser(), id);
    }

    private static Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("candidate_a_id", UUID.class),
                rs.getObject("candidate_b_id", UUID.class), rs.getString("match_type"), rs.getDouble("confidence"),
                rs.getString("features"), rs.getString("status"), rs.getObject("winner_id", UUID.class),
                rs.getString("merge_data"), rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
