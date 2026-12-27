package com.nexoai.ontology.core.connector;

import java.util.List;
import java.util.Set;

/** Reads one kind of source. Implementations hold no state and never keep all records in memory. */
public interface DataSourceConnector {

    /** Receives records one after the other. */
    interface Sink {
        void accept(SourceRow row);

        /** A record that cannot be read at all, for example a line with too many columns. */
        void reject(SourceRow row, String reason);
    }

    /**
     * @param cursor   where the next load continues, or null if every load is a full one
     * @param complete whether the sink received every record that exists at the source
     */
    record Fetched(String cursor, boolean complete) {}

    record Column(String name, String type, boolean nullable) {}

    /** A foreign key: values of {@code column} are ids in {@code table}. */
    record Reference(String column, String table, String referencedColumn) {}

    record SourceSchema(List<Column> columns, List<Reference> references) {}

    ConnectorType type();

    /** Paths of secret values in the configuration, see {@link com.nexoai.ontology.core.crypto.SecretFields}. */
    Set<String> secrets();

    /** Checks the configuration without contacting the source. */
    void validate(ConnectorConfig config);

    /** The server the secrets are sent to. When it changes, they have to be entered again. */
    String target(ConnectorConfig config);

    /** Contacts the source and describes what it found. */
    String test(ConnectorConfig config);

    SourceSchema inspect(ConnectorConfig config);

    /** @param cursor from the previous load, or null for a full load */
    Fetched fetch(ConnectorConfig config, String cursor, Sink sink);
}
