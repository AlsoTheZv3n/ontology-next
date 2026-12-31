package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.llm.LlmMessage.Role;
import com.nexoai.ontology.core.llm.LlmMessage.ToolCall;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Anthropic Messages API. */
class AnthropicProvider implements LlmProvider {

    private final LlmProperties.Endpoint endpoint;
    private final int maxTokens;
    private final LlmHttp http;

    AnthropicProvider(LlmProperties properties, HttpClient client, ObjectMapper mapper) {
        this.endpoint = properties.anthropic();
        this.maxTokens = properties.maxTokens();
        this.http = new LlmHttp(name(), client, mapper,
                Map.of("x-api-key", endpoint.apiKey(), "anthropic-version", "2023-06-01"), properties.timeout());
    }

    @Override
    public String name() {
        return "anthropic";
    }

    @Override
    public String model() {
        return endpoint.model();
    }

    @Override
    public boolean local() {
        return endpoint.local();
    }

    @Override
    public void verifyModel() {
        http.get(endpoint.baseUrl() + "/v1/models/" + model());
    }

    @Override
    public LlmResponse chat(String systemPrompt, List<LlmMessage> messages, List<LlmToolDefinition> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        body.put("max_tokens", maxTokens);
        body.put("system", systemPrompt);
        body.put("messages", convert(messages));
        if (!tools.isEmpty()) {
            body.put("tools", tools.stream().map(t -> Map.of("name", t.name(), "description", t.description(),
                    "input_schema", t.parameters())).toList());
        }
        JsonNode answer = http.post(endpoint.baseUrl() + "/v1/messages", body);

        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode block : answer.path("content")) {
            switch (block.path("type").asString("")) {
                case "text" -> text.append(block.path("text").asString(""));
                case "tool_use" -> calls.add(new ToolCall(block.path("id").asString(), block.path("name").asString(),
                        block.path("input")));
                default -> { }
            }
        }
        if (text.isEmpty() && calls.isEmpty()) {
            throw new LlmException(LlmException.Kind.BAD_ANSWER, "The model gave an empty answer");
        }
        return new LlmResponse(text.toString(), calls, answer.at("/usage/input_tokens").asInt(0),
                answer.at("/usage/output_tokens").asInt(0));
    }

    /** All results of one assistant turn belong into the one user turn that follows it. */
    private static List<Map<String, Object>> convert(List<LlmMessage> messages) {
        List<Map<String, Object>> converted = new ArrayList<>();
        List<Object> results = null;
        for (LlmMessage message : messages) {
            if (message.role() == Role.TOOL) {
                if (results == null) {
                    results = new ArrayList<>();
                    converted.add(Map.of("role", "user", "content", results));
                }
                results.add(Map.of("type", "tool_result", "tool_use_id", message.toolCallId(), "content", message.content()));
                continue;
            }
            results = null;
            if (message.role() == Role.USER) {
                converted.add(Map.of("role", "user", "content", message.content()));
                continue;
            }
            List<Object> blocks = new ArrayList<>();
            // The API refuses empty text blocks
            if (!message.content().isBlank()) blocks.add(Map.of("type", "text", "text", message.content()));
            for (ToolCall call : message.toolCalls()) {
                blocks.add(Map.of("type", "tool_use", "id", call.id(), "name", call.name(), "input", call.arguments()));
            }
            converted.add(Map.of("role", "assistant", "content", blocks));
        }
        return converted;
    }
}
