package com.nexoai.ontology.core.agent;

import com.nexoai.ontology.core.access.AccessChannel;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.llm.LlmToolDefinition;
import com.nexoai.ontology.core.security.CurrentUser;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/** All tools of the agent, limited to what the user on whose behalf it acts may do. */
@Component
class AgentTools {

    private final Map<String, AgentTool> tools = new LinkedHashMap<>();
    private final List<AgentToolset> toolsets;

    AgentTools(List<AgentToolset> toolsets) {
        this.toolsets = toolsets;
        for (AgentToolset toolset : toolsets) {
            for (AgentTool tool : toolset.tools()) {
                if (tools.put(tool.definition().name(), tool) != null) {
                    throw new IllegalStateException("Two agent tools are named " + tool.definition().name());
                }
            }
        }
    }

    List<LlmToolDefinition> definitions() {
        return toolsets.stream().filter(AgentToolset::relevant).flatMap(s -> s.tools().stream()).filter(t -> CurrentUser.has(t.permission())).map(AgentTool::definition).toList();
    }

    /** @param seen receives the type and the properties of every object that the tool reads */
    Object run(String name, JsonNode arguments, UUID sessionId, BiConsumer<UUID, JsonNode> seen) {
        AgentTool tool = tools.get(name);
        if (tool == null) throw new OntologyException(ErrorCode.NOT_FOUND, "There is no tool " + name);
        CurrentUser.requirePermission(tool.permission());
        return AccessChannel.asAgent(sessionId, seen, () -> tool.function().run(arguments, sessionId));
    }
}
