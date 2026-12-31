package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.llm.LlmMessage.ToolCall;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Ollama chat API, for models on own hardware. */
class OllamaProvider implements LlmProvider {

    private final LlmProperties.Endpoint endpoint;
    private final int maxTokens;
    private final LlmHttp http;

    OllamaProvider(LlmProperties properties, HttpClient client, ObjectMapper mapper) {
        this.endpoint = properties.ollama();
        this.maxTokens = properties.maxTokens();
        this.http = new LlmHttp(name(), client, mapper, Map.of(), properties.timeout());
    }

    @Override
    public String name() {
        return "ollama";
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
        boolean installed = http.get(endpoint.baseUrl() + "/api/tags").path("models").valueStream()
                .map(m -> m.path("name").asString("")).anyMatch(n -> n.equals(model()) || n.equals(model() + ":latest"));
        if (!installed) {
            throw new LlmException(LlmException.Kind.CONFIGURATION, "Ollama does not have the model " + model()
                    + ". Install it with: ollama pull " + model());
        }
    }

    @Override
    public LlmResponse chat(String systemPrompt, List<LlmMessage> messages, List<LlmToolDefinition> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        body.put("stream", false);
        body.put("options", Map.of("num_predict", maxTokens));
        List<Map<String, Object>> converted = new ArrayList<>(List.of(Map.of("role", "system", "content", systemPrompt)));
        messages.forEach(m -> converted.add(convert(m)));
        body.put("messages", converted);
        if (!tools.isEmpty()) body.put("tools", OpenAiProvider.functions(tools));

        JsonNode answer = http.post(endpoint.baseUrl() + "/api/chat", body);
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : answer.at("/message/tool_calls")) {
            // Older versions send no ids
            calls.add(new ToolCall(call.path("id").asString("call_" + UUID.randomUUID()),
                    call.at("/function/name").asString(), call.at("/function/arguments")));
        }
        String text = answer.at("/message/content").asString("");
        if (text.isBlank() && calls.isEmpty()) {
            throw new LlmException(LlmException.Kind.BAD_ANSWER, "The model gave an empty answer");
        }
        return new LlmResponse(text, calls, answer.path("prompt_eval_count").asInt(0), answer.path("eval_count").asInt(0));
    }

    private static Map<String, Object> convert(LlmMessage message) {
        Map<String, Object> converted = new LinkedHashMap<>();
        converted.put("role", message.role().name().toLowerCase(Locale.ROOT));
        converted.put("content", message.content());
        if (!message.toolCalls().isEmpty()) {
            converted.put("tool_calls", message.toolCalls().stream().map(call -> Map.of("function",
                    Map.of("name", call.name(), "arguments", call.arguments()))).toList());
        }
        if (message.toolName() != null) converted.put("tool_name", message.toolName());
        return converted;
    }
}
