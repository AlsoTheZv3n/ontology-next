package com.nexoai.ontology.core.notification;

import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * How a person wants to be informed outside of the application.
 *
 * @param events events for this channel; empty for all
 * @param digest for EMAIL: one message a day instead of one per event
 * @param config for SLACK and TEAMS {@code webhookUrl}
 */
public record Preference(Channel channel, List<EventType> events, boolean digest, ObjectNode config) {

    boolean wants(EventType event) {
        return events.isEmpty() || events.contains(event);
    }
}
