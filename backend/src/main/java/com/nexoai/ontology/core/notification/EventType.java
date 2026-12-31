package com.nexoai.ontology.core.notification;

/** What people are informed about. The texts are in messages/notifications_*.properties. */
public enum EventType {
    /** Someone mentioned the person in a comment. */
    MENTION,
    /** An object the person watches has a new comment. */
    WATCH_UPDATE,
    /** An action waits for approval. */
    APPROVAL_PENDING,
    /** Possible duplicates wait for a decision. */
    REVIEW_QUEUE,
    /** A data source could not be loaded. */
    SYNC_FAILED,
    /** A data source delivered nothing for longer than expected. */
    SOURCE_OVERDUE,
    /** A run of a workflow failed. */
    WORKFLOW_FAILED,
    /** A message that a workflow sends. */
    WORKFLOW_MESSAGE,
    /** Somebody lifted the restrictions of their data profile. */
    EMERGENCY_ACCESS,
    /** A connection to another service needs a new consent. */
    CONNECTION_EXPIRED
}
