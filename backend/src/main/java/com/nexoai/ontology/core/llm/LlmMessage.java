package com.nexoai.ontology.core.llm;

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * One turn of a conversation. An assistant turn carries the tool calls the model made; each of them
 * is answered by a tool turn with the same call id, as all providers require.
 */
public record LlmMessage(Role role, String content, List<ToolCall> toolCalls, String toolCallId, String toolName) {

    public enum Role { USER, ASSISTANT, TOOL }

    public record ToolCall(String id, String name, JsonNode arguments) {}

    public static LlmMessage user(String content) {
        return new LlmMessage(Role.USER, content, List.of(), null, null);
    }

    public static LlmMessage assistant(String content, List<ToolCall> toolCalls) {
        return new LlmMessage(Role.ASSISTANT, content, toolCalls, null, null);
    }

    public static LlmMessage toolResult(ToolCall call, String content) {
        return new LlmMessage(Role.TOOL, content, List.of(), call.id(), call.name());
    }
}
