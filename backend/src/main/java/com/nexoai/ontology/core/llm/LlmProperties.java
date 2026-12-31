package com.nexoai.ontology.core.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Settings under {@code nexo.llm}. A provider is configured when its model is set. There is no default
 * model, because models are retired and a name in the code would stop working one day.
 */
@ConfigurationProperties("nexo.llm")
public record LlmProperties(
        /** Provider that is used: none, anthropic, openai or ollama. */
        @DefaultValue("none") String provider,
        @DefaultValue("4096") int maxTokens,
        @DefaultValue("120s") Duration timeout,
        /** Whether the application refuses to start if a workspace does not allow any configured provider. */
        @DefaultValue("false") boolean strictWorkspaces,
        /** Price of a million tokens that the model reads, in the currency the operator counts in; null if unknown. */
        BigDecimal inputPrice,
        BigDecimal outputPrice,
        @DefaultValue Endpoint anthropic,
        /** Also for servers that offer the same API, such as vLLM. */
        @DefaultValue Endpoint openai,
        @DefaultValue Endpoint ollama) {

    /** @param local whether the endpoint runs on infrastructure of the operator */
    public record Endpoint(@DefaultValue("") String baseUrl, @DefaultValue("") String apiKey,
                           @DefaultValue("") String model, @DefaultValue("false") boolean local) {}
}
