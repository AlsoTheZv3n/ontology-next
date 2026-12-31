package com.nexoai.ontology.core.versioning;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nexoai.ontology.adapters.out.persistence.entity.SchemaVersionEntity;
import com.nexoai.ontology.adapters.out.persistence.repository.JpaSchemaVersionRepository;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional
public class SchemaVersioningService {

    private final JpaSchemaVersionRepository versionRepository;
    private final ObjectMapper objectMapper;

    /**
     * Create a new schema version snapshot.
     */
    public SchemaVersionEntity createVersion(UUID objectTypeId, JsonNode schemaSnapshot,
                                              String changeSummary, boolean isBreaking, String createdBy) {
        int nextVersion = versionRepository.findTopByObjectTypeIdOrderByVersionDesc(objectTypeId)
                .map(v -> v.getVersion() + 1)
                .orElse(1);

        return versionRepository.save(SchemaVersionEntity.builder()
                .objectTypeId(objectTypeId)
                .tenantId(TenantContext.getTenantId())
                .version(nextVersion)
                .schemaSnapshot(schemaSnapshot.toString())
                .changeSummary(changeSummary)
                .isBreaking(isBreaking)
                .createdBy(createdBy)
                .build());
    }

    public record Version(int version, JsonNode schemaSnapshot, String changeSummary, boolean isBreaking, Instant createdAt, String createdBy) {}

    /** All versions of an object type, the newest first. */
    @Transactional(readOnly = true)
    public List<Version> versions(UUID objectTypeId) {
        return versionRepository.findByObjectTypeIdOrderByVersionDesc(objectTypeId).stream().map(v -> new Version(v.getVersion(),
                objectMapper.readTree(v.getSchemaSnapshot() == null ? "{}" : v.getSchemaSnapshot()), v.getChangeSummary() == null ? "" : v.getChangeSummary(),
                v.isBreaking(), v.getCreatedAt(), v.getCreatedBy() == null ? "system" : v.getCreatedBy())).toList();
    }
}
