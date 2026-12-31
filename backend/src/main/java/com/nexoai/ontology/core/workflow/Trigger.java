package com.nexoai.ontology.core.workflow;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * What starts a workflow.
 *
 * @param objectType for object events: only this type
 * @param linkType   for link events: only this type
 * @param properties for OBJECT_UPDATED: only if one of these changed
 * @param condition  formula over the {@code trigger}; the workflow starts only if it is true
 * @param cron       for SCHEDULE, with seconds, in UTC
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record Trigger(Type type, String objectType, String linkType, List<String> properties, String condition, String cron) {

    public enum Type { MANUAL, OBJECT_CREATED, OBJECT_UPDATED, OBJECT_DELETED, LINK_CREATED, LINK_DELETED, SCHEDULE }

    public static final Trigger MANUAL = new Trigger(Type.MANUAL, null, null, null, null, null);

    boolean onObject() {
        return type.name().startsWith("OBJECT_");
    }

    boolean onLink() {
        return type.name().startsWith("LINK_");
    }
}
