package com.nexoai.ontology.core.domain;

/** How carefully the values of a property have to be handled. */
public enum Sensitivity {
    NONE,
    /** Names a person, directly or together with other values. */
    IDENTIFYING,
    /** Says something about a person's health. */
    CLINICAL
}
