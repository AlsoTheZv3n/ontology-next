package com.nexoai.ontology.core.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SecretsGuardTest {

    private static final String JWT = "k3J9vQ2xLm8Zr5Tn1Wc7Yb4Hd6Fg0SpA9";
    private static final String KEY = "3q2+7wABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhs=";

    private static SecurityProperties properties(String jwtSecret, Duration lifetime, String metricsToken) {
        return new SecurityProperties(
                new SecurityProperties.Jwt(jwtSecret, "nexo", lifetime, Duration.ofDays(14)),
                new SecurityProperties.Registration(false), null, null, null, List.of(), metricsToken);
    }

    private static List<String> check(String jwtSecret, String encryptionKey, String metricsToken) {
        return SecretsGuard.check(properties(jwtSecret, Duration.ofMinutes(15), metricsToken), encryptionKey);
    }

    @Test
    void random_secrets_are_accepted() {
        assertThat(check(JWT, KEY, "")).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "nexo-ontology-super-secret-key-that-is-at-least-256-bits-long!",
            "CHANGE_ME_TO_A_RANDOM_256_BIT_STRING",
            "dev-only-jwt-secret-dev-only-jwt-secret-dev-only",
            "too-short",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void weak_jwt_secrets_are_rejected(String secret) {
        assertThat(check(secret, KEY, "")).singleElement().asString().contains("JWT_SECRET");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "ZGV2LW9ubHktZW5jcnlwdGlvbi1rZXktMzItYnl0ZXM=",
            "CHANGE_ME_BASE64_OF_32_BYTES"})
    void weak_encryption_keys_are_rejected(String key) {
        assertThat(check(JWT, key, "")).singleElement().asString().contains("NEXO_ENCRYPTION_KEY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"changeme", "short"})
    void weak_metrics_tokens_are_rejected(String token) {
        assertThat(check(JWT, KEY, token)).singleElement().asString().contains("METRICS_TOKEN");
    }

    @Test
    void long_lived_access_tokens_are_rejected() {
        assertThat(SecretsGuard.check(properties(JWT, Duration.ofDays(1), ""), KEY))
                .singleElement().asString().contains("access-token-lifetime");
    }
}
