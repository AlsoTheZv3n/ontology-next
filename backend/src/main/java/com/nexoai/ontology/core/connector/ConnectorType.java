package com.nexoai.ontology.core.connector;

public enum ConnectorType {
    JDBC(true), REST_API(true), CSV(true),
    /** Changes of a database table arrive as events. */
    CDC(false),
    /** Another system sends the records to the API. */
    PUSH(false);

    private final boolean fetched;

    ConnectorType(boolean fetched) {
        this.fetched = fetched;
    }

    /** Whether the platform loads the data itself, on a schedule or on request. */
    public boolean fetched() {
        return fetched;
    }
}
