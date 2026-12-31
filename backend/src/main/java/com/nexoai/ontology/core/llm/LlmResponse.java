package com.nexoai.ontology.core.llm;

import java.util.List;

public record LlmResponse(String content, List<LlmMessage.ToolCall> toolCalls, int inputTokens, int outputTokens) {}
