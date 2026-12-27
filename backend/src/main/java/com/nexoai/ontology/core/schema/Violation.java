package com.nexoai.ontology.core.schema;

/** One reason why a value was refused. */
public record Violation(String field, String message) {}
