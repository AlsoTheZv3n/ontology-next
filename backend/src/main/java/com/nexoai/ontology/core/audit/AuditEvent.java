package com.nexoai.ontology.core.audit;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.UUID;

/** Something that happened in a workspace, and who did it. */
public record AuditEvent(UUID id, String category, String type, String actor, String resourceType, UUID resourceId, JsonNode details,
                         String ipAddress, Instant createdAt) {}
