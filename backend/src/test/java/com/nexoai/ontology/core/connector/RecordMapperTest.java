package com.nexoai.ontology.core.connector;

import com.nexoai.ontology.core.connector.ColumnMapping.Conversion;
import com.nexoai.ontology.core.exception.OntologyException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecordMapperTest {

    private final RecordMapper mapper = new RecordMapper(new ObjectMapper());

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "NUMBER   |       | 1'234.50             | 1234.50",
            "NUMBER   |       | 1,234.50             | 1234.50",
            "NUMBER   | ,     | 1.234,50             | 1234.50",
            "NUMBER   | ,     | -0,5                 | -0.5",
            "BOOLEAN  |       | Ja                   | true",
            "BOOLEAN  |       | 0                    | false",
            "DATE     |       | 2024-02-29           | 2024-02-29",
            "DATE     |       | 2024-02-29T10:00:00Z | 2024-02-29",
            "DATE     | d.M.yyyy | 1.2.2024          | 2024-02-01",
            "DATETIME |       | 2024-02-29 10:00:00+01 | 2024-02-29T09:00:00Z",
            "DATETIME |       | 2024-02-29T10:00     | 2024-02-29T10:00:00Z",
            "DATETIME |       | 2024-02-29           | 2024-02-29T00:00:00Z",
            "DATETIME | dd.MM.yyyy HH:mm | 29.02.2024 10:30 | 2024-02-29T10:30:00Z",
            "DATETIME | yyyyMMdd | 20240229          | 2024-02-29T00:00:00Z",
            "TEXT     |       | 007                  | 007",
            "JSON     |       | [1]                  | [1]"})
    void conversions(Conversion type, String format, String input, String expected) {
        var result = mapper.convert(JsonNodeFactory.instance.stringNode(input), new ColumnMapping("p", type, format));
        assertThat(result.isValueNode() ? result.asString() : result.toString()).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"NUMBER,,abc", "NUMBER,,1.2.3", "DATE,dd.MM.yyyy,31.02.2024", "DATE,,29.02.2024", "DATETIME,,yesterday", "BOOLEAN,,maybe", "JSON,,{"})
    void unreadable_values_are_named(Conversion type, String format, String input) {
        assertThatThrownBy(() -> mapper.convert(JsonNodeFactory.instance.stringNode(input), new ColumnMapping("p", type, format)))
                .hasMessageContaining("cannot be read as " + type);
    }

    @Test
    void seconds_and_milliseconds() {
        assertThat(mapper.convert(JsonNodeFactory.instance.numberNode(1_700_000_000), new ColumnMapping("p", Conversion.DATETIME, null)).asString()).isEqualTo("2023-11-14T22:13:20Z");
        assertThat(mapper.convert(JsonNodeFactory.instance.numberNode(1_700_000_000_000L), new ColumnMapping("p", Conversion.DATETIME, null)).asString()).isEqualTo("2023-11-14T22:13:20Z");
    }

    @Test
    void formats_are_checked_when_saving() {
        RecordMapper.check(new ColumnMapping("p", Conversion.DATE, "dd.MM.yyyy"));
        assertThatThrownBy(() -> RecordMapper.check(new ColumnMapping("p", Conversion.DATE, "foo"))).isInstanceOf(OntologyException.class);
        assertThatThrownBy(() -> RecordMapper.check(new ColumnMapping("p", Conversion.NUMBER, ";"))).isInstanceOf(OntologyException.class);
    }
}
