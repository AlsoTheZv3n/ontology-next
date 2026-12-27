package com.nexoai.ontology.core.workflow;

import lombok.With;
import tools.jackson.databind.node.ArrayNode;

import java.time.Instant;
import java.util.UUID;

/** @param steps see docs/workflows.md; secrets in them are encrypted */
@With
public record Workflow(UUID id, String name, String description, Trigger trigger, ArrayNode steps, boolean active,
                       String createdBy, Instant createdAt, Instant updatedAt, Instant nextRunAt) {}
