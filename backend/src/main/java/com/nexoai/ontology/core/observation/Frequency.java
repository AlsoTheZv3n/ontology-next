package com.nexoai.ontology.core.observation;

import java.time.Duration;
import java.time.Instant;

public enum Frequency {
    DAILY(0, 1), WEEKLY(6, 7), MONTHLY(27, 31), QUARTERLY(80, 100), YEARLY(350, 380);

    private final int minDays;
    private final int maxDays;

    Frequency(int minDays, int maxDays) {
        this.minDays = minDays;
        this.maxDays = maxDays;
    }

    /**
     * By the length of the period. Null if it is none of these, such as the first nine months of a year.
     * A financial year can have 52 or 53 weeks, and a quarter 12 to 14.
     */
    public static Frequency of(Instant start, Instant end) {
        long days = Duration.between(start, end).toDays();
        for (Frequency f : values()) if (days >= f.minDays && days <= f.maxDays) return f;
        return null;
    }
}
