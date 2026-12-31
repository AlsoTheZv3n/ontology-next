package com.nexoai.ontology.core.observation;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/** Tells whether the last value of a series is older than it should be. */
public final class Freshness {

    private Freshness() {}

    /**
     * How old the last value of a series can be: one period, plus the time until the next one is published. Annual reports
     * appear up to four months after the end of the year, monthly statistics up to six weeks after the month.
     */
    static Duration allowance(Frequency frequency) {
        return Duration.ofDays(switch (frequency) {
            case DAILY -> 5;   // a long weekend
            case WEEKLY -> 16;
            case MONTHLY -> 80;
            case QUARTERLY -> 190;
            case YEARLY -> 500;
        });
    }

    /** @param overdueSources names of the sources that have not delivered for longer than expected */
    public static boolean isStale(Observation last, Set<String> overdueSources, Instant now) {
        return last.source() != null && overdueSources.contains(last.source())
                || last.frequency() != null && last.end().plus(allowance(last.frequency())).isBefore(now);
    }
}
