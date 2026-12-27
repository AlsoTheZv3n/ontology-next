package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.llm.LlmMessage.ToolCall;
import com.nexoai.ontology.core.llm.LlmProperties.Endpoint;
import com.nexoai.ontology.support.StubServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The contract with each provider: a conversation with a tool call, against answers in the format of
 * their API documentation (src/test/resources/llm). What is sent is compared with a file as well.
 */
class LlmProviderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<LlmToolDefinition> TOOLS = List.of(new LlmToolDefinition("count", "Counts objects",
            Map.of("type", "object", "properties", Map.of("type", Map.of("type", "string")), "required", List.of("type"))));

    private final StubServer server = new StubServer();

    @AfterEach
    void stop() {
        server.close();
    }

    private LlmGateway gateway(String provider, String model) {
        Endpoint none = new Endpoint("", "", "", false);
        Endpoint endpoint = new Endpoint(server.url(""), "key", model, false);
        return new LlmGateway(new LlmProperties(provider, 1000, Duration.ofSeconds(2), null, null, provider.equals("anthropic") ? endpoint : none,
                provider.equals("openai") ? endpoint : none, provider.equals("ollama") ? endpoint : none), HttpClient.newHttpClient(), JSON);
    }

    private static String fixture(String name) throws Exception {
        return Files.readString(Path.of("src/test/resources/llm", name));
    }

    @ParameterizedTest
    @CsvSource({"anthropic,/v1/messages", "openai,/chat/completions", "ollama,/api/chat"})
    void a_tool_call_and_its_result_are_sent_back_in_the_format_of_the_provider(String name, String path) throws Exception {
        LlmProvider provider = gateway(name, "model-1").current();
        server.enqueue(200, fixture(name + "-tool-call.json"));
        server.enqueue(200, fixture(name + "-answer.json"));

        LlmResponse first = provider.chat("Be brief.", List.of(LlmMessage.user("How many customers?")), TOOLS);
        assertThat(first.toolCalls()).hasSize(2);
        assertThat(first.toolCalls()).allSatisfy(c -> assertThat(c.name()).isEqualTo("count"));
        assertThat(first.toolCalls().getFirst().arguments().path("type").asString()).isEqualTo("Customer");
        ToolCall a = first.toolCalls().get(0), b = first.toolCalls().get(1);

        LlmResponse second = provider.chat("Be brief.", List.of(LlmMessage.user("How many customers?"),
                LlmMessage.assistant(first.content(), first.toolCalls()), LlmMessage.toolResult(a, "{\"data\":42}"),
                LlmMessage.toolResult(b, "{\"data\":7}")), TOOLS);
        assertThat(second.content()).isEqualTo("There are 42 customers and 7 orders.");
        assertThat(second.toolCalls()).isEmpty();
        assertThat(second.inputTokens()).isEqualTo(120);
        assertThat(second.outputTokens()).isEqualTo(12);

        assertThat(server.requests()).allSatisfy(r -> assertThat(r.path()).isEqualTo(path));
        String sent = server.requests().get(1).body().replace(a.id(), "CALL_A").replace(b.id(), "CALL_B");
        JsonNode expected = JSON.readTree(fixture(name + "-request.json").replace(a.id(), "CALL_A").replace(b.id(), "CALL_B"));
        assertThat(JSON.readTree(sent)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"anthropic", "openai", "ollama"})
    void failures_are_errors_and_never_answers(String name) {
        LlmProvider provider = gateway(name, "model-1").current();
        List<LlmMessage> question = List.of(LlmMessage.user("?"));
        server.enqueue(401, "{\"error\":{\"message\":\"invalid key\"}}");
        assertThatThrownBy(() -> provider.chat("", question, List.of())).isInstanceOf(LlmException.class)
                .hasMessageContaining("invalid key").satisfies(e -> assertThat(((LlmException) e).kind()).isEqualTo(LlmException.Kind.CONFIGURATION));
        server.enqueue(200, "<html>");
        assertThatThrownBy(() -> provider.chat("", question, List.of())).isInstanceOf(LlmException.class);
        server.enqueue(200, "{}");
        assertThatThrownBy(() -> provider.chat("", question, List.of())).hasMessageContaining("empty answer");
        server.close();
        assertThatThrownBy(() -> provider.chat("", question, List.of()))
                .satisfies(e -> assertThat(((LlmException) e).kind()).isEqualTo(LlmException.Kind.UNREACHABLE));
    }

    @Test
    void a_busy_provider_is_asked_again() throws Exception {
        server.enqueue(529, "{}");
        server.enqueue(200, fixture("anthropic-answer.json"));
        assertThat(gateway("anthropic", "model-1").current().chat("", List.of(LlmMessage.user("?")), List.of()).content()).startsWith("There are");
    }

    @Test
    void a_slow_provider_does_not_block_forever() {
        server.answer(r -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new StubServer.Answer(200, "{}", Map.of());
        });
        long start = System.nanoTime();
        assertThatThrownBy(() -> gateway("openai", "m").current().chat("", List.of(LlmMessage.user("?")), List.of())).isInstanceOf(LlmException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void the_configuration_is_checked_at_startup() {
        assertThatThrownBy(() -> gateway("anthropic", "")).hasMessageContaining("nexo.llm.anthropic.model is not set");
        assertThatThrownBy(() -> gateway("claude", "x")).hasMessageContaining("Unknown nexo.llm.provider");
        server.otherwise(404, "{\"error\":{\"message\":\"model: retired-model\"}}");
        assertThatThrownBy(() -> gateway("anthropic", "retired-model").verify()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("retired-model");
        server.otherwise(200, "{\"models\":[{\"name\":\"qwen:latest\"}]}");
        gateway("ollama", "qwen").verify();
        assertThatThrownBy(() -> gateway("ollama", "llama").verify()).hasMessageContaining("ollama pull llama");
        server.otherwise(500, "");
        gateway("openai", "m").verify();   // not reachable now is no reason to refuse the start
        assertThat(gateway("none", "").available()).isFalse();
    }
}
