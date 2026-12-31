package com.nexoai.ontology.core.quality;

import com.nexoai.ontology.core.quality.DataQualityService.Rule;
import com.nexoai.ontology.core.quality.DataQualityService.RuleType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class RuleTest {

    private static boolean holds(RuleType type, String value, String json) {
        return DataQualityService.holds(new Rule(null, "p", type, value, "m", null), json == null ? null : new ObjectMapper().readTree(json));
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {"REQUIRED,,\"a\",true", "REQUIRED,,\" \",false", "REQUIRED,,,false", "REQUIRED,,0,true", "MIN_LENGTH,3,\"ab\",false", "MIN_LENGTH,3,,true",
            "MAX_LENGTH,2,`[1,2,3]`,false", "MIN,1.5,1.5,true", "MIN,1.5,1.4,false", "MAX,5,\"4\",false", "REGEX,[A-Z]{2}\\d+,\"CH12\",true", "REGEX,[A-Z]{2}\\d+,\"xCH12\",false"})
    void rules(RuleType type, String value, String json, boolean expected) {
        assertThat(holds(type, value, json)).isEqualTo(expected);
    }

    @Test
    @Timeout(2)
    void an_expensive_pattern_does_no_harm() {
        assertThat(holds(RuleType.REGEX, "(a+)+$", '"' + "a".repeat(5_000) + "!\"")).isFalse();
    }
}
