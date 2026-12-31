package com.nexoai.ontology.core.action;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** A named, governed change to objects of one type. */
public record ActionType(UUID id, String name, String displayName, String description, UUID targetTypeId,
                         String targetType, Operation operation, boolean requiresApproval,
                         boolean allowSelfApproval, List<Rule> validationRules, List<SideEffectConfig> sideEffects,
                         Instant createdAt) {

    public enum Operation { CREATE, UPDATE, DELETE }

    /** {@code rule} is NOT_NULL, MIN:n, MAX:n or REGEX:pattern. */
    public record Rule(String property, String rule, String errorMessage) {}

    public record SideEffectConfig(String type, JsonNode config) {}
}
