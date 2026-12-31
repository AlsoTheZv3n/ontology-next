package com.nexoai.ontology.core.security;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Refuses to start with a missing, short or publicly known secret. Only the dev profile, which
 * ships its own values, is exempt.
 */
@Component
@RequiredArgsConstructor
public class SecretsGuard {

    /** Values that are, or once were, in this repository. */
    static final Set<String> PUBLIC_VALUES = Set.of(
            "nexo-ontology-super-secret-key-that-is-at-least-256-bits-long!",
            "CHANGE_ME_TO_A_RANDOM_256_BIT_STRING",
            "CHANGE_ME_BASE64_OF_32_BYTES",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "dev-only-jwt-secret-dev-only-jwt-secret-dev-only",
            "ZGV2LW9ubHktZW5jcnlwdGlvbi1rZXktMzItYnl0ZXM=",
            "nexo-n8n-secret", "nexo_secret", "changeme", "CHANGE_ME");

    private final Environment environment;
    private final SecurityProperties properties;

    @Value("${nexo.encryption.key:}")
    private String encryptionKey;

    @PostConstruct
    void verify() {
        if (environment.acceptsProfiles(Profiles.of("dev"))) return;
        List<String> problems = check(properties, encryptionKey);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Insecure configuration: " + String.join("; ", problems));
        }
    }

    static List<String> check(SecurityProperties p, String encryptionKey) {
        List<String> problems = new ArrayList<>();
        String jwtSecret = p.jwt() == null ? null : p.jwt().secret();
        checkSecret(problems, "nexo.security.jwt.secret (JWT_SECRET)", jwtSecret, 32);
        checkSecret(problems, "nexo.encryption.key (NEXO_ENCRYPTION_KEY)", encryptionKey, 44);
        if (p.metricsToken() != null && !p.metricsToken().isEmpty()) {
            checkSecret(problems, "nexo.security.metrics-token (METRICS_TOKEN)", p.metricsToken(), 24);
        }
        if (p.jwt() != null && p.jwt().accessTokenLifetime().compareTo(Duration.ofHours(1)) > 0) {
            problems.add("nexo.security.jwt.access-token-lifetime must not exceed one hour");
        }
        return problems;
    }

    private static void checkSecret(List<String> problems, String name, String value, int minBytes) {
        if (value == null || value.isBlank()) {
            problems.add(name + " is not set");
        } else if (PUBLIC_VALUES.contains(value)) {
            problems.add(name + " is a published default");
        } else if (value.getBytes(StandardCharsets.UTF_8).length < minBytes) {
            problems.add(name + " is shorter than " + minBytes + " bytes");
        } else if (value.chars().distinct().count() < 8) {
            problems.add(name + " is not random");
        }
    }
}
