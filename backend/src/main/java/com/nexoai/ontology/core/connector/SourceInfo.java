package com.nexoai.ontology.core.connector;

import java.time.Duration;
import java.time.Instant;

/**
 * What everyone who sees data may know about its source.
 *
 * @param overdue nothing arrived for longer than expected
 */
public record SourceInfo(String name, String displayName, String attribution, String termsUrl, Instant lastDeliveryAt, boolean overdue) {

    public static SourceInfo of(DataSource s, Instant now) {
        Integer hours = s.terms().expectedIntervalHours();
        Instant last = s.lastSyncedAt() == null ? s.createdAt() : s.lastSyncedAt();
        return new SourceInfo(s.apiName(), s.displayName(), s.terms().attribution(), s.terms().url(), s.lastSyncedAt(),
                hours != null && last.plus(Duration.ofHours(hours)).isBefore(now));
    }
}
