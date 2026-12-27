package com.nexoai.ontology.core.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/** Settings under {@code nexo.security}. Secrets have no default; see {@link SecretsGuard}. */
@ConfigurationProperties("nexo.security")
public record SecurityProperties(
        Jwt jwt,
        @DefaultValue Registration registration,
        @DefaultValue Login login,
        @DefaultValue Cookie cookie,
        @DefaultValue PlatformAdmin platformAdmin,
        /** Origins that may call the API from a browser and open WebSockets. */
        @DefaultValue List<String> allowedOrigins,
        /** Bearer token for /actuator/prometheus. Empty disables scraping. */
        @DefaultValue("") String metricsToken) {

    public record Jwt(
            String secret,
            @DefaultValue("nexo-ontology") String issuer,
            @DefaultValue("15m") Duration accessTokenLifetime,
            @DefaultValue("14d") Duration refreshTokenLifetime) {}

    /** Whether strangers can create a workspace of their own. */
    public record Registration(@DefaultValue("false") boolean enabled) {}

    public record Login(
            @DefaultValue("5") int attemptsPerAccount,
            @DefaultValue("50") int attemptsPerAddress,
            @DefaultValue("15m") Duration window) {}

    public record Cookie(@DefaultValue("true") boolean secure) {}

    /** Creates the first platform administrator when none exists. */
    public record PlatformAdmin(@DefaultValue("") String email, @DefaultValue("") String password) {}
}
