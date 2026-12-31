package com.nexoai.ontology.core.observation;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Reads dates and times of values. A date stands for its beginning in UTC. */
public final class Moments {

    private Moments() {}

    /** @throws IllegalArgumentException if the text is neither a date nor a time with its offset */
    public static Instant parse(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            Instant moment = text.length() == 10 ? LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant() : OffsetDateTime.parse(text).toInstant();
            int year = moment.atOffset(ZoneOffset.UTC).getYear();
            if (year >= 1000 && year <= 9999) return moment;
        } catch (DateTimeException e) {
            // reported below
        }
        throw new IllegalArgumentException("'" + text + "' is not a date such as 2026-12-31 or a time such as 2026-12-31T16:00:00Z");
    }

    /** Midnight in UTC as a date, any other moment as a time. */
    public static String format(Instant moment) {
        if (moment == null) return null;
        String text = moment.toString();
        return text.endsWith("T00:00:00Z") ? text.substring(0, text.length() - 10) : text;
    }
}
