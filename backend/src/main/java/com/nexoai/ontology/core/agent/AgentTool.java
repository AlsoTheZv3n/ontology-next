package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.llm.LlmToolDefinition;
import com.nexoai.ontology.core.security.Permission;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/** Something the agent can do. It is offered and run only if the user has the permission. */
public record AgentTool(LlmToolDefinition definition, Permission permission, Function function) {

    @FunctionalInterface
    public interface Function {
        /** The result is given to the model as JSON. */
        Object run(JsonNode arguments, UUID sessionId);
    }

    public static AgentTool of(String name, String description, Permission permission, ToolSchema schema, Function function) {
        return new AgentTool(new LlmToolDefinition(name, description, schema.build()), permission, function);
    }
}
