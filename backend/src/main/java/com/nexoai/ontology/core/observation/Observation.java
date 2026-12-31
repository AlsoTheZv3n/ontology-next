package com.nexoai.ontology.core.observation;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * A value of a metric for a period or at a moment.
 *
 * @param start        null for a value at the moment {@code end}
 * @param frequency    null for periods of an unusual length
 * @param source       name of the data source; null if it was entered here
 * @param reference    where the value stands at the source, such as the number of a filing
 * @param knownFrom    when the value was published, or stored if nobody said when that was
 * @param supersededAt when another value for the same period took its place; null for the current one
 */
public record Observation(Instant start, Instant end, BigDecimal value, String unit, String currency, Frequency frequency, String source, String reference,
                          Instant knownFrom, Instant supersededAt, Instant fetchedAt) {}
