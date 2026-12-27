package com.nexoai.ontology.core.files;

import com.nexoai.ontology.core.crypto.CryptoService;
import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Addresses under which a browser can download one file without a login, for a few minutes. The token
 * contains tenant, file and end of validity and is signed.
 */
@Component
@RequiredArgsConstructor
public class DownloadLinks {

    private static final Duration LIFETIME = Duration.ofMinutes(10);

    public record Link(String url, Instant expiresAt) {}

    public record Target(UUID tenantId, UUID fileId) {}

    private final CryptoService crypto;
    private final Clock clock;

    public Link create(UUID fileId) {
        Instant expires = clock.instant().plus(LIFETIME);
        String payload = TenantContext.getTenantId() + "." + fileId + "." + expires.getEpochSecond();
        return new Link("/api/v1/downloads/" + payload + "." + sign(payload), Instant.ofEpochSecond(expires.getEpochSecond()));
    }

    public Target verify(String token) {
        int end = token.lastIndexOf('.');
        String[] parts = token.split("\\.");
        if (parts.length != 4 || !MessageDigest.isEqual(bytes(sign(token.substring(0, end))), bytes(parts[3]))) {
            throw new OntologyException(ErrorCode.NOT_FOUND, "This link is not valid");
        }
        if (clock.instant().getEpochSecond() > Long.parseLong(parts[2])) throw new OntologyException(ErrorCode.NOT_FOUND, "This link has expired");
        return new Target(UUID.fromString(parts[0]), UUID.fromString(parts[1]));
    }

    private String sign(String payload) {
        return crypto.hash("download:" + payload);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
