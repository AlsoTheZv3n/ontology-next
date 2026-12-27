package com.nexoai.ontology.core.llm;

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

/** Chooses the provider for a request and checks the configuration at startup. */
@Component
@EnableConfigurationProperties(LlmProperties.class)
@Slf4j
public class LlmGateway {

    private final List<LlmProvider> configured;
    private final String selected;
    private final LlmProperties properties;

    public LlmGateway(LlmProperties properties, HttpClient client, ObjectMapper mapper) {
        this.properties = properties;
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

    /** The provider of the current tenant. */
    public LlmProvider current() {
        return find(selected).orElseThrow(() -> new LlmException(LlmException.Kind.CONFIGURATION,
                "No language model is configured. The operator sets one with NEXO_LLM_PROVIDER."));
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

    /** A wrong model or key stops the application; a provider that is not reachable right now does not. */
    @EventListener(ApplicationReadyEvent.class)
    public void verify() {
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
