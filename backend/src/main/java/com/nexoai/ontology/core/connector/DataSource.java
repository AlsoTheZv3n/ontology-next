package com.nexoai.ontology.core.connector;

import lombok.With;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A source of objects of one type.
 *
 * @param config        secrets are encrypted
 * @param cron          when it is loaded (UTC); null for only on request
 * @param sourceTable   table whose change events belong to this source
 * @param deleteMissing whether objects that a full load no longer contains are deleted
 * @param priority      when sources overlap, the lowest number wins
 * @param terms         what has to be said about the source; may be null in part
 * @param synthetic     someone declared that it delivers invented data only, see docs/adr/0005-medical-data.md
 * @param overdueSince  when people were told that nothing arrives; null while the source delivers
 */
@With
public record DataSource(UUID id, String apiName, String displayName, ConnectorType type, ObjectNode config,
                         UUID objectTypeId, Map<String, ColumnMapping> columnMapping, List<LinkMapping> linkMappings,
                         String cron, String sourceTable, boolean deleteMissing, int priority, boolean active,
                         String cursor, Instant nextRunAt, Instant runningUntil, int consecutiveFailures,
                         Instant lastSyncedAt, Instant createdAt, Terms terms, Instant overdueSince, boolean synthetic) {

    /**
     * @param attribution           text that has to appear next to the data
     * @param url                   the terms of use
     * @param expectedIntervalHours how often something new arrives at the latest
     */
    public record Terms(String attribution, String url, Integer expectedIntervalHours) {
        public static final Terms NONE = new Terms(null, null, null);
    }
}
