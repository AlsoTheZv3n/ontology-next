package com.nexoai.ontology.core.crypto;

/** Stores encrypted secrets of the current tenant. */
public interface SecretHolder {

    /** Encrypts what is stored in clear or under an older key with the active key. Returns the number of changed rows. */
    int reseal();
}
