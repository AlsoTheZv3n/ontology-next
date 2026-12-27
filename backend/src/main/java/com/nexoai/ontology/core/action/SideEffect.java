package com.nexoai.ontology.core.action;

import tools.jackson.databind.JsonNode;

/** Something that happens outside after an action was executed. Runs as a job, with retries. */
public interface SideEffect {

    String type();

    /** Fails when the configuration cannot work, so that mistakes show when the action is defined. */
    void validate(JsonNode config);

    /** Throws when it did not succeed; it is then tried again. */
    void execute(JsonNode config, ActionType type, ActionRecord record);
}
