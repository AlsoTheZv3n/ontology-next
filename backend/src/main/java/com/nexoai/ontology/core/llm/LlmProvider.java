package com.nexoai.ontology.core.llm;

import java.util.List;

/** A language model behind an HTTP API. Used only through {@link LlmGateway}, which decides what may be sent to it. */
interface LlmProvider {

    String name();

    String model();

    /** Whether requests stay on infrastructure of the operator. */
    boolean local();

    /** @throws LlmException if there is no usable answer */
    LlmResponse chat(String systemPrompt, List<LlmMessage> messages, List<LlmToolDefinition> tools);

    /** Asks the provider for the model. Fails with {@link LlmException} if it does not exist. */
    void verifyModel();
}
