package com.nexoai.ontology.core.domain;

/** What happens to a property that the object type does not define. */
public enum UnknownProperties {
    /** The write is refused. */
    REJECT,
    /** The object is written without it; the property is kept in rejected_records. */
    QUARANTINE
}
