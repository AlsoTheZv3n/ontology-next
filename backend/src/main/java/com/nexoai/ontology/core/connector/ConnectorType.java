package com.nexoai.ontology.core.connector;

public enum ConnectorType {
    JDBC(true), REST_API(true), CSV(true),
    /** A server with medical records. It delivers objects of several types with their links. */
    FHIR(true),
    /** Changes of a database table arrive as events. */
    CDC(false),
    /** Another system sends the records to the API. */
    PUSH(false);

    private final boolean fetched;

    ConnectorType(boolean fetched) {
        this.fetched = fetched;
    }

    /** Whether the records of a source belong to one object type. */
    public boolean singleType() {
        return this != PUSH && this != FHIR;
    }

    /** Whether the platform loads the data itself, on a schedule or on request. */
    public boolean fetched() {
        return fetched;
    }
}
