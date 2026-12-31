package com.nexoai.ontology.core.identity;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Length over composition rules (NIST SP 800-63B). */
final class PasswordPolicy {

    static final int MIN_LENGTH = 12;
    /** bcrypt ignores everything after 72 bytes. */
    static final int MAX_BYTES = 72;

    private PasswordPolicy() {}

    static void check(String password, String email) {
        if (password == null || password.length() < MIN_LENGTH) {
            throw invalid("The password needs at least " + MIN_LENGTH + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw invalid("The password must not be longer than " + MAX_BYTES + " bytes");
        }
        if (password.chars().distinct().count() < 5) {
            throw invalid("The password repeats too few characters");
        }
        String local = email.substring(0, Math.max(0, email.indexOf('@'))).toLowerCase(Locale.ROOT);
        if (local.length() >= 4 && password.toLowerCase(Locale.ROOT).contains(local)) {
            throw invalid("The password must not contain the e-mail address");
        }
    }

    private static OntologyException invalid(String message) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, message);
    }
}
