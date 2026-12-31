package com.nexoai.ontology.core.agent;

import java.util.List;

/** A group of tools. Every bean of this type is available to the agent. */
public interface AgentToolset {

    List<AgentTool> tools();

    /** Whether the workspace has what the tools work with. If not, they are not offered. */
    default boolean relevant() {
        return true;
    }
}
