package com.nexoai.ontology.core.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * An opaque credential that names its tenant: {@code <prefix><tenant as 32 hex digits>_<256 random bits>}.
 *
 * Because the tenant is part of the credential, its hash is looked up inside that tenant and
 * row-level security applies to the lookup. Changing the tenant part yields a different hash.
 */
public record TenantBoundSecret(UUID tenantId, String value) {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TENANT_LENGTH = 32;

    public static TenantBoundSecret create(String prefix, UUID tenantId) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return new TenantBoundSecret(tenantId, prefix + tenantId.toString().replace("-", "") + "_"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(secret));
    }

    public static Optional<TenantBoundSecret> parse(String prefix, String raw) {
        if (raw == null || raw.length() > 200 || !raw.startsWith(prefix)) return Optional.empty();
        String rest = raw.substring(prefix.length());
        if (rest.length() < TENANT_LENGTH + 40 || rest.charAt(TENANT_LENGTH) != '_') return Optional.empty();
        try {
            byte[] id = HexFormat.of().parseHex(rest, 0, TENANT_LENGTH);
            var buffer = java.nio.ByteBuffer.wrap(id);
            return Optional.of(new TenantBoundSecret(new UUID(buffer.getLong(), buffer.getLong()), raw));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** SHA-256 is sufficient here: the secret has 256 random bits, so it cannot be guessed. */
    public String hash() {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** First characters of the random part, to recognise a credential in a list. */
    public String hint() {
        int start = value.length() - 43;
        return value.substring(start, start + 8);
    }

    @Override
    public String toString() {
        return "TenantBoundSecret[tenant=" + tenantId + "]";
    }
}
