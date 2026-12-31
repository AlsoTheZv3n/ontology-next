package com.nexoai.ontology.core.connector;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.util.Locale;

/**
 * Where the value of a source column goes. In JSON either the name of a property or
 * {@code {"property": "birthday", "type": "DATE", "format": "dd.MM.yyyy"}}.
 *
 * @param type   conversion; null keeps the value as the source delivers it
 * @param format for dates a pattern, for numbers the decimal separator ({@code .} or {@code ,})
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ColumnMapping(String property, Conversion type, String format) {

    public enum Conversion { TEXT, NUMBER, BOOLEAN, DATE, DATETIME, JSON }

    public ColumnMapping(String property) {
        this(property, null, null);
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static ColumnMapping of(JsonNode node) {
        if (node.isString()) return new ColumnMapping(node.stringValue());
        String type = node.path("type").asString("");
        try {
            return new ColumnMapping(node.path("property").asString(""),
                    type.isEmpty() ? null : Conversion.valueOf(type.toUpperCase(Locale.ROOT)), node.path("format").asString(null));
        } catch (IllegalArgumentException e) {
            throw ConnectorConfig.invalid("Unknown conversion " + type + " in the column mapping");
        }
    }
}
