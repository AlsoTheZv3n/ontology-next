package com.nexoai.ontology.core.llm;

import java.util.Map;

/** @param parameters JSON schema of the arguments */
public record LlmToolDefinition(String name, String description, Map<String, Object> parameters) {}
