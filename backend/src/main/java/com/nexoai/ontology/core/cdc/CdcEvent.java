package com.nexoai.ontology.core.cdc;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A change of a table row, as Debezium describes it.
 *
 * @param channel   {@code topic.prefix} of the Debezium connector
 * @param table     with schema, for example {@code public.customers}
 * @param operation c, r (row of the first snapshot), u, d or t (truncate)
 * @param before    for a deletion at least the key columns
 * @param timestamp of the change at the source in milliseconds, or 0
 */
public record CdcEvent(String channel, String table, String operation, ObjectNode before, ObjectNode after, long timestamp) {

    /** Reads the envelope of an event, with or without the schema part. */
    public static CdcEvent parse(JsonNode value) {
        JsonNode envelope = value.path("payload").isObject() ? value.path("payload") : value;
        JsonNode source = envelope.path("source");
        String operation = envelope.path("op").asString(""), table = source.path("table").asString("");
        if (operation.isEmpty() || table.isEmpty()) throw new IllegalArgumentException("Not a change event of Debezium");
        String schema = source.path("schema").asString("");
        return new CdcEvent(source.path("name").asString(""), schema.isEmpty() ? table : schema + "." + table, operation,
                envelope.path("before") instanceof ObjectNode before ? before : null,
                envelope.path("after") instanceof ObjectNode after ? after : null, source.path("ts_ms").asLong(0));
    }

    public boolean deletion() {
        return operation.equals("d");
    }
}
