package com.nexoai.ontology.core.vault;

import com.nexoai.ontology.core.crypto.CryptoService;
import com.nexoai.ontology.core.crypto.SecretHolder;
import com.nexoai.ontology.core.jobs.JobQueue;
import com.nexoai.ontology.core.tenant.TenantContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The keys with which the data of each workspace is encrypted. They are stored encrypted with the master key of
 * the installation ({@link CryptoService}), so changing that one does not touch any data.
 */
@Component
public class TenantKeys implements SecretHolder {

    public enum Status { ACTIVE, RETIRING, RETIRED }

    /** @param sweptAt when all data was last found to be under this key; null if it still has to be looked through */
    public record Info(int version, Status status, Instant createdAt, Instant sweptAt) {}

    /** Keys that are derived from one: for encrypting, for hashes that make values findable, and for signing. */
    record Key(int version, Status status, SecretKeySpec encryption, SecretKeySpec index, SecretKeySpec log) {}

    /** Signs entries of the access log. */
    public record LogKey(int version, SecretKeySpec key) {
        public String sign(String text) {
            return HexFormat.of().formatHex(hmac(key, text));
        }
    }


    private record Cached(List<Key> keys, Instant until) {}

    /** The job that looks through all data, {@link ResealJob}. */
    static final String SWEEP = "RESEAL";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final CryptoService crypto;
    private final JobQueue jobs;
    private final TransactionTemplate separate;
    private final Duration cacheTime;
    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    /** @param cacheTime how long another instance may go on writing with the previous key */
    TenantKeys(JdbcTemplate jdbc, CryptoService crypto, JobQueue jobs, PlatformTransactionManager transactions, @Value("${nexo.encryption.key-cache:30s}") Duration cacheTime) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.jobs = jobs;
        this.cacheTime = cacheTime;
        // A key outlives the change that needed it first, even if that change is rolled back
        this.separate = new TransactionTemplate(transactions);
        this.separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The key for new values. The first use creates it. */
    Key active() {
        return keys().stream().filter(k -> k.status() == Status.ACTIVE).findFirst().orElseGet(() -> {
            separate.executeWithoutResult(status -> {
                int created = jdbc.update("INSERT INTO tenant_keys (version, wrapped_key) VALUES (1, ?) ON CONFLICT DO NOTHING", crypto.encrypt(fresh()));
                if (created > 0) jobs.enqueueOnce(SWEEP, SWEEP, Map.of());   // there can be data from before
            });
            forget();
            return keys().stream().filter(k -> k.status() == Status.ACTIVE).findFirst().orElseThrow();
        });
    }

    public LogKey logKey() {
        Key key = active();
        return new LogKey(key.version(), key.log());
    }

    /** Always the same for the same text, also after the key was changed. */
    public String pseudonym(String text) {
        active();
        return "P-" + HexFormat.of().withUpperCase().formatHex(hmac(version(1).index(), "pseudonym|" + text), 0, 5);
    }

    public LogKey logKey(int version) {
        return new LogKey(version, version(version).log());
    }

    /** Keys under which values can currently be found, the active one first. */
    List<Key> searchable() {
        return keys().stream().filter(k -> k.status() != Status.RETIRED).toList();
    }

    Key version(int version) {
        return find(version, false);
    }

    private Key find(int version, boolean again) {
        return keys().stream().filter(k -> k.version() == version).findFirst().orElseGet(() -> {
            if (again) throw new IllegalStateException("The key " + version + " of the workspace does not exist");
            forget();   // another instance has changed the key
            return find(version, true);
        });
    }

    private List<Key> keys() {
        UUID tenant = TenantContext.getTenantId();
        Cached cached = cache.get(tenant);
        if (cached != null && cached.until().isAfter(Instant.now())) return cached.keys();
        // A transaction that keeps showing the state at its beginning would miss the last rotation
        boolean snapshot = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() != null;
        List<Key> keys = snapshot ? separate.execute(status -> load()) : load();
        cache.put(tenant, new Cached(keys, Instant.now().plus(cacheTime)));
        return keys;
    }

    private List<Key> load() {
        return jdbc.query("SELECT version, status, wrapped_key FROM tenant_keys ORDER BY version DESC", (rs, i) -> {
            byte[] key = Base64.getDecoder().decode(crypto.decrypt(rs.getString(3)));
            return new Key(rs.getInt(1), Status.valueOf(rs.getString(2)), derive(key, "encryption", "AES"), derive(key, "index", "HmacSHA256"), derive(key, "log", "HmacSHA256"));
        });
    }

    private void forget() {
        cache.remove(TenantContext.getTenantId());
    }

    /** Makes a new key the active one. The previous one stays readable. Returns the new version. */
    int rotate() {
        int version = separate.execute(status -> {
            int next = jdbc.queryForObject("SELECT COALESCE(max(version), 0) + 1 FROM tenant_keys", Integer.class);
            jdbc.update("UPDATE tenant_keys SET status = 'RETIRING' WHERE status = 'ACTIVE'");
            jdbc.update("INSERT INTO tenant_keys (version, wrapped_key) VALUES (?, ?)", next, crypto.encrypt(fresh()));
            return next;
        });
        forget();
        return version;
    }

    /** All data was looked through and is under the active key. */
    void swept() {
        active();
        separate.executeWithoutResult(status -> {
            jdbc.update("UPDATE tenant_keys SET status = 'RETIRED' WHERE status = 'RETIRING'");
            jdbc.update("UPDATE tenant_keys SET swept_at = now() WHERE status = 'ACTIVE'");
        });
        forget();
    }

    /** The data has to be looked through, because more of it is to be encrypted than before. */
    void unswept() {
        jdbc.update("UPDATE tenant_keys SET swept_at = NULL WHERE status = 'ACTIVE'");
    }

    boolean needsSweep() {
        return !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM tenant_keys WHERE status = 'ACTIVE' AND swept_at IS NOT NULL)", Boolean.class));
    }

    /** Whether every instance of the application has noticed the last rotation. */
    boolean settled() {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT NOT EXISTS (SELECT 1 FROM tenant_keys WHERE status = 'RETIRING')
                    OR (SELECT created_at FROM tenant_keys WHERE status = 'ACTIVE') < clock_timestamp() - ? * interval '1 second'
                """, Boolean.class, cacheTime.toMillis() / 1000.0));
    }

    Duration cacheTime() {
        return cacheTime;
    }

    public List<Info> all() {
        return jdbc.query("SELECT version, status, created_at, swept_at FROM tenant_keys ORDER BY version DESC", (rs, i) -> {
            OffsetDateTime swept = rs.getObject(4, OffsetDateTime.class);
            return new Info(rs.getInt(1), Status.valueOf(rs.getString(2)), rs.getObject(3, OffsetDateTime.class).toInstant(), swept == null ? null : swept.toInstant());
        });
    }

    /** After a change of the master key. */
    @Override
    public int reseal() {
        record Row(int version, String wrapped) {}
        int changed = 0;
        for (Row row : jdbc.query("SELECT version, wrapped_key FROM tenant_keys", (rs, i) -> new Row(rs.getInt(1), rs.getString(2)))) {
            if (crypto.usesActiveKey(row.wrapped())) continue;
            changed += jdbc.update("UPDATE tenant_keys SET wrapped_key = ? WHERE version = ? AND wrapped_key = ?", crypto.encrypt(crypto.decrypt(row.wrapped())), row.version(), row.wrapped());
        }
        return changed;
    }

    private static String fresh() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static SecretKeySpec derive(byte[] key, String purpose, String algorithm) {
        return new SecretKeySpec(hmac(new SecretKeySpec(key, "HmacSHA256"), "nexo:" + purpose), algorithm);
    }

    static byte[] hmac(SecretKeySpec key, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
