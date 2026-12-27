package com.nexoai.ontology.core.domain;

/** Types of a property. How a value of each type is checked and stored: {@code PropertyValidator}. */
public enum PropertyDataType {
    STRING,
    INTEGER,
    /** Binary floating point, for measurements. */
    FLOAT,
    /** Decimal number without loss, for amounts. */
    DECIMAL,
    BOOLEAN,
    /** Calendar date, {@code 2026-12-31}. */
    DATE,
    /** Point in time, stored in UTC with milliseconds. */
    DATETIME,
    /** One of the values that the property lists. */
    ENUM,
    /** {@code {"lat": …, "lon": …}} */
    GEO_POINT,
    JSON,
    ARRAY;

    public boolean isNumeric() {
        return this == INTEGER || this == FLOAT || this == DECIMAL;
    }

    /** Whether values have an order. Dates are stored so that their text sorts chronologically. */
    public boolean isOrdered() {
        return isNumeric() || this == STRING || this == DATE || this == DATETIME || this == ENUM;
    }
}
