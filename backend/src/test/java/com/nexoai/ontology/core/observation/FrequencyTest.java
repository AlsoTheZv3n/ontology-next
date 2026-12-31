package com.nexoai.ontology.core.observation;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class FrequencyTest {

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "2025-01-01, 2025-12-31, YEARLY",
            "2023-10-01, 2024-09-28, YEARLY",      // 52 weeks, Apple
            "2016-09-25, 2017-09-30, YEARLY",      // 53 weeks
            "2025-01-01, 2025-03-31, QUARTERLY",
            "2022-10-01, 2022-12-31, QUARTERLY",   // 14 weeks are 97 days
            "2025-02-01, 2025-02-28, MONTHLY",
            "2025-01-01, 2025-01-31, MONTHLY",
            "2025-01-06, 2025-01-12, WEEKLY",
            "2025-01-06, 2025-01-06, DAILY",
            "2025-01-01, 2025-06-30, -",           // the first six months
            "2025-01-01, 2025-09-30, -"})
    void follows_from_the_length_of_the_period(String start, String end, Frequency expected) {
        assertThat(Frequency.of(Moments.parse(start), Moments.parse(end))).isEqualTo(expected);
    }
}
