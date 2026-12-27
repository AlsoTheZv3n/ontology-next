package com.nexoai.ontology.core.notification;

import tools.jackson.databind.node.ObjectNode;

/** Delivers messages in one way. */
public interface NotificationChannel {

    /**
     * @param recipient e-mail address of the person; null for a room
     * @param link      address in the user interface, or null
     * @param footer    explains why the person gets this; null for a room
     */
    record Message(String recipient, String title, String body, String link, String footer) {}

    Channel channel();

    /** Whether the operator has set up what the channel needs. */
    default boolean available() {
        return true;
    }

    /**
     * @param config settings of the person for this channel, with readable secrets
     * @throws RuntimeException if the message was not accepted; it is sent again later
     */
    void send(Message message, ObjectNode config);
}
