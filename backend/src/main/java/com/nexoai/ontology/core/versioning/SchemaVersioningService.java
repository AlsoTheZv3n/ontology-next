package com.nexoai.ontology.core.versioning;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.nexoai.ontology.adapters.out.persistence.entity.SchemaVersionEntity;
import com.nexoai.ontology.adapters.out.persistence.repository.*;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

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

    /**
     * Get all schema versions for an object type.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getSchemaVersions(UUID objectTypeId) {
        return versionRepository.findByObjectTypeIdOrderByVersionDesc(objectTypeId).stream()
                .map(v -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("version", v.getVersion());
                    map.put("schemaSnapshot", parseJson(v.getSchemaSnapshot()));
                    map.put("changeSummary", v.getChangeSummary() != null ? v.getChangeSummary() : "");
                    map.put("isBreaking", v.isBreaking());
                    map.put("createdAt", v.getCreatedAt());
                    map.put("createdBy", v.getCreatedBy() != null ? v.getCreatedBy() : "system");
                    return map;
                })
                .toList();
    }

    private JsonNode parseJson(String json) {
        if (json == null) return objectMapper.createObjectNode();
        try { return objectMapper.readTree(json); }
        catch (Exception e) { return objectMapper.createObjectNode(); }
    }
}
