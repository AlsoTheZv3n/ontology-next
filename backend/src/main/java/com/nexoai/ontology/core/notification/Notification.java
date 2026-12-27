package com.nexoai.ontology.core.notification;

import java.time.Instant;
import java.util.UUID;

/** @param link path in the user interface, or null */
public record Notification(UUID id, String type, String title, String message, String link, boolean read, Instant createdAt) {}
