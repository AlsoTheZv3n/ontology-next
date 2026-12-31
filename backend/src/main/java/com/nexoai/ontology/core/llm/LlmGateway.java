package com.nexoai.ontology.core.llm;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.pseudonym.Pseudonyms;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Chooses the provider for a request and checks the configuration at startup. It is the only way to a language model: it asks
 * {@link LlmPolicy} which providers the workspace allows, and removes from every message to an external one what names people.
 */
@Component
@EnableConfigurationProperties(LlmProperties.class)
@Slf4j
public class LlmGateway {

    static final List<String> PROVIDERS = List.of("anthropic", "openai", "ollama");

    /** @param local whether requests stay on infrastructure of the operator */
    public record Info(String provider, String model, boolean local) {
        private static Info of(LlmProvider p) {
            return new Info(p.name(), p.model(), p.local());
        }
    }

    private final List<LlmProvider> configured;
    private final String selected;
    private final LlmProperties properties;
    private final LlmPolicy policy;

    public LlmGateway(LlmProperties properties, HttpClient client, ObjectMapper mapper, LlmPolicy policy) {
        this.properties = properties;
        this.policy = policy;
        this.selected = properties.provider();
        List<LlmProvider> all = List.of(new AnthropicProvider(properties, client, mapper),
                new OpenAiProvider(properties, client, mapper), new OllamaProvider(properties, client, mapper));
        this.configured = all.stream().filter(p -> !p.model().isBlank()).toList();
        if (selected.equals("none")) return;
        if (all.stream().noneMatch(p -> p.name().equals(selected))) {
            throw new IllegalStateException("Unknown nexo.llm.provider '" + selected
                    + "'. Use none, anthropic, openai or ollama.");
        }
        if (!available()) {
            throw new IllegalStateException("nexo.llm.provider is '" + selected + "', but nexo.llm." + selected
                    + ".model is not set");
        }
    }

    private Optional<LlmProvider> find(String name) {
        return configured.stream().filter(p -> p.name().equals(name)).findFirst();
    }

    /** A model that the current workspace may use. */
    public Model current() {
        List<String> allowed = policy.allowed();
        return choose(allowed).map(Model::new).orElseThrow(() -> available()
                ? new OntologyException(ErrorCode.FORBIDDEN, "This workspace allows only these language models: " + String.join(", ", allowed) + ". None of them is configured.")
                : new LlmException(LlmException.Kind.CONFIGURATION, "No language model is configured. The operator sets one with NEXO_LLM_PROVIDER."));
    }

    /** The one that the operator chose, or else another configured one that is allowed. */
    private Optional<LlmProvider> choose(List<String> allowed) {
        if (!available()) return Optional.empty();
        return Stream.concat(find(selected).stream(), configured.stream()).filter(p -> LlmPolicy.allows(allowed, p.name(), p.local())).findFirst();
    }

    /** What is used for the current workspace; null for nothing. */
    public Info info() {
        return choose(policy.allowed()).map(Info::of).orElse(null);
    }

    public List<Info> configured() {
        return available() ? configured.stream().map(Info::of).toList() : List.of();
    }

    /** A provider, for the duration of one task. */
    public static final class Model {
        private final LlmProvider provider;

        private Model(LlmProvider provider) {
            this.provider = provider;
        }

        public String model() {
            return provider.model();
        }

        public boolean local() {
            return provider.local();
        }

        /** @param names what must not reach an external provider; can be null for a local one */
        public LlmResponse chat(String systemPrompt, List<LlmMessage> messages, List<LlmToolDefinition> tools, Pseudonyms names) {
            if (names == null) {
                if (!provider.local()) throw new IllegalArgumentException("Nothing goes to an external provider without a check for data that names people");
                return provider.chat(systemPrompt, messages, tools);
            }
            return provider.chat(names.hide(systemPrompt), messages.stream().map(m -> new LlmMessage(m.role(), names.hide(m.content()), m.toolCalls().stream()
                    .map(c -> new LlmMessage.ToolCall(c.id(), c.name(), names.hide(c.arguments()))).toList(), m.toolCallId(), m.toolName())).toList(), tools);
        }
    }

    /** What the tokens cost, or null if the operator has entered no prices. */
    public BigDecimal cost(int inputTokens, int outputTokens) {
        if (properties.inputPrice() == null || properties.outputPrice() == null) return null;
        return properties.inputPrice().multiply(BigDecimal.valueOf(inputTokens)).add(properties.outputPrice().multiply(BigDecimal.valueOf(outputTokens)))
                .movePointLeft(6).setScale(6, RoundingMode.HALF_UP);
    }

    public final boolean available() {
        return find(selected).isPresent();
    }

    /** Whether every workspace can use what is configured. Requests are refused anyway; this tells the operator before somebody asks. */
    private void verifyWorkspaces() {
        if (!available()) return;
        List<String> without = policy.restrictions().entrySet().stream().filter(e -> choose(e.getValue()).isEmpty())
                .map(e -> e.getKey() + " (allows " + String.join(", ", e.getValue()) + ")").toList();
        if (without.isEmpty()) return;
        String problem = "The configured language models " + configured().stream().map(Info::provider).toList() + " are not allowed in these workspaces: " + String.join("; ", without);
        if (properties.strictWorkspaces()) throw new IllegalStateException(problem + ". Configure one that is, or set NEXO_LLM_STRICT_WORKSPACES=false to start without the agent there.");
        log.warn("{}. The agent does not work there.", problem);
    }

    /** A wrong model or key stops the application; a provider that is not reachable right now does not. */
    @EventListener(ApplicationReadyEvent.class)
    public void verify() {
        verifyWorkspaces();
        find(selected).ifPresent(provider -> {
            try {
                provider.verifyModel();
                log.info("Language model: {} ({})", provider.model(), provider.name());
            } catch (LlmException e) {
                if (e.kind() == LlmException.Kind.CONFIGURATION) {
                    throw new IllegalStateException("The configured model '" + provider.model() + "' cannot be used: "
                            + e.getMessage(), e);
                }
                log.warn("Could not verify the model {}: {}", provider.model(), e.getMessage());
            }
        });
    }
}
