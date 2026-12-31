package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.llm.LlmMessage.ToolCall;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** OpenAI Chat Completions API, and servers that offer the same. */
class OpenAiProvider implements LlmProvider {

    private final LlmProperties.Endpoint endpoint;
    private final int maxTokens;
    private final ObjectMapper mapper;
    private final LlmHttp http;

    OpenAiProvider(LlmProperties properties, HttpClient client, ObjectMapper mapper) {
        this.endpoint = properties.openai();
        this.maxTokens = properties.maxTokens();
        this.mapper = mapper;
        this.http = new LlmHttp(name(), client, mapper, Map.of("Authorization", "Bearer " + endpoint.apiKey()),
                properties.timeout());
    }

    @Override
    public String name() {
        return "openai";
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
        http.get(endpoint.baseUrl() + "/models/" + model());
    }

    @Override
    public LlmResponse chat(String systemPrompt, List<LlmMessage> messages, List<LlmToolDefinition> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        // OpenAI replaced max_tokens; compatible servers still expect it
        body.put(endpoint.baseUrl().contains("api.openai.com") ? "max_completion_tokens" : "max_tokens", maxTokens);
        List<Map<String, Object>> converted = new ArrayList<>(List.of(Map.of("role", "system", "content", systemPrompt)));
        messages.forEach(m -> converted.add(convert(m)));
        body.put("messages", converted);
        if (!tools.isEmpty()) body.put("tools", functions(tools));

        JsonNode answer = http.post(endpoint.baseUrl() + "/chat/completions", body);
        JsonNode message = answer.at("/choices/0/message");
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : message.path("tool_calls")) {
            calls.add(new ToolCall(call.path("id").asString(), call.at("/function/name").asString(),
                    arguments(call.at("/function/arguments").asString("{}"))));
        }
        String text = message.path("content").asString("");
        if (text.isBlank() && calls.isEmpty()) {
            throw new LlmException(LlmException.Kind.BAD_ANSWER, "The model gave an empty answer");
        }
        return new LlmResponse(text, calls, answer.at("/usage/prompt_tokens").asInt(0),
                answer.at("/usage/completion_tokens").asInt(0));
    }

    /** The arguments are JSON inside a string, and the model can get it wrong. */
    private JsonNode arguments(String json) {
        try {
            return mapper.readTree(json.isBlank() ? "{}" : json);
        } catch (JacksonException e) {
            throw new LlmException(LlmException.Kind.BAD_ANSWER, "The model called a tool with invalid arguments", e);
        }
    }

    private static Map<String, Object> convert(LlmMessage message) {
        Map<String, Object> converted = new LinkedHashMap<>();
        converted.put("role", message.role().name().toLowerCase(Locale.ROOT));
        converted.put("content", message.content());
        if (!message.toolCalls().isEmpty()) {
            converted.put("tool_calls", message.toolCalls().stream().map(call -> Map.of("id", call.id(), "type", "function",
                    "function", Map.of("name", call.name(), "arguments", call.arguments().toString()))).toList());
        }
        if (message.toolCallId() != null) converted.put("tool_call_id", message.toolCallId());
        return converted;
    }

    static List<Map<String, Object>> functions(List<LlmToolDefinition> tools) {
        return tools.stream().map(t -> Map.<String, Object>of("type", "function", "function", Map.of("name", t.name(),
                "description", t.description(), "parameters", t.parameters()))).toList();
    }
}
