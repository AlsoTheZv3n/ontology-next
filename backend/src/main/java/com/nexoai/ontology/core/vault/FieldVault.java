package com.nexoai.ontology.core.vault;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.TenantKeys.Key;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Encrypts identifying values on their way into the database and decrypts them on their way out, see
 * docs/adr/0006-field-encryption.md.
 *
 * In place of a value, {@code properties} holds {@code {"$sealed": …, "$index": …}}. The index is a keyed hash: whoever has
 * the key can look for a value, and nobody else can find out by trying.
 */
@Component
@RequiredArgsConstructor
public class FieldVault {

    static final String SEALED = "$sealed", INDEX = "$index";
    private static final String TEXT = "sealed:";
    private static final String HASHED = "~", TRACE = "hash:";
    private static final int IV = 12;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final TenantKeys keys;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    /** Encrypts the values of one object type. Knows its identifying properties, so it is made once per batch. */
    public final class Sealer {
        private final UUID typeId;
        private final Set<String> identifying;

        private Sealer(UUID typeId, Set<String> identifying) {
            this.typeId = typeId;
            this.identifying = identifying;
        }

        /** Whether objects of this type name people. */
        public boolean active() {
            return !identifying.isEmpty();
        }

        public boolean covers(String property) {
            return identifying.contains(property);
        }

        /** The form in which properties are stored. */
        public JsonNode seal(JsonNode properties) {
            if (!(properties instanceof ObjectNode given)) return properties;
            ObjectNode sealed = null;
            for (Map.Entry<String, JsonNode> e : given.properties()) {
                JsonNode value = e.getValue();
                if (isSealed(value)) throw new OntologyException(ErrorCode.VALIDATION_FAILED, e.getKey() + ": the name " + SEALED + " is reserved");
                if (value.isNull() || !identifying.contains(e.getKey())) continue;
                if (sealed == null) sealed = given.deepCopy();
                ObjectNode envelope = JsonNodeFactory.instance.objectNode().put(SEALED, encrypt(value.toString(), e.getKey()));
                if (value.isValueNode()) envelope.put(INDEX, index(keys.active(), e.getKey(), value));
                sealed.set(e.getKey(), envelope);
            }
            return sealed == null ? given : sealed;
        }

        /** Properties for places where nobody has to know whom they are about, such as workflows and other systems. */
        public JsonNode anonymous(JsonNode properties) {
            if (!active() || !(properties instanceof ObjectNode given)) return properties;
            return given.deepCopy().remove(identifying);
        }

        /** What takes the place of a value in records that only have to show that it changed. */
        public String trace(String property, String value) {
            return value == null || !identifying.contains(property) ? value : TRACE + hash(keys.active(), typeId + "|" + property + "|" + value);
        }

        /** The value of the primary key as it is stored. */
        public String key(String property, String value) {
            return value == null || !identifying.contains(property) ? value : HASHED + hash(keys.active(), typeId + "|key|" + value);
        }

        public Set<String> blockingKeys(Set<String> plain) {
            if (!active() || plain.isEmpty()) return plain;
            Key key = keys.active();
            Set<String> hashed = new HashSet<>();
            plain.forEach(k -> hashed.add(HASHED + hash(key, typeId + "|block|" + k)));
            return hashed;
        }

        /** The id at a source as it is stored, for finding it again. */
        public String externalId(String id) {
            return id == null || !active() ? id : HASHED + hash(keys.active(), typeId + "|source|" + id);
        }

        /** The id at a source, readable for those who may see it. Null if it is stored in clear anyway. */
        public String externalRef(String id) {
            return id == null || !active() ? null : sealText(id);
        }

        private String index(Key key, String property, JsonNode value) {
            return hash(key, typeId + "|" + property + "|" + comparable(value));
        }
    }

    public Sealer sealer(UUID typeId) {
        return new Sealer(typeId, new HashSet<>(jdbc.queryForList("SELECT api_name FROM property_types WHERE object_type_id = ? AND sensitivity = 'IDENTIFYING'", String.class, typeId)));
    }

    // Finding ----------------------------------------------------------------------------------------

    /**
     * Stored forms of a value, as documents that {@code properties} has to contain: under every key that is in use, and
     * in clear for data that is not encrypted yet.
     */
    public List<ObjectNode> containing(UUID typeId, String property, JsonNode value) {
        if (!value.isValueNode()) throw new OntologyException(ErrorCode.VALIDATION_FAILED, property + " is encrypted and can only be compared with a single value");
        List<ObjectNode> forms = new ArrayList<>();
        for (Key key : keys.searchable()) {
            ObjectNode form = JsonNodeFactory.instance.objectNode();
            form.putObject(property).put(INDEX, hash(key, typeId + "|" + property + "|" + comparable(value)));
            forms.add(form);
        }
        ObjectNode plain = JsonNodeFactory.instance.objectNode();
        plain.set(property, value);
        forms.add(plain);
        return forms;
    }

    /** All stored forms of some texts, and the way back. */
    public record Lookup(Map<String, String> originals) {
        public String[] stored() {
            return originals.keySet().toArray(String[]::new);
        }

        public String original(String stored) {
            return originals.get(stored);
        }
    }

    public Lookup externalIds(UUID typeId, Collection<String> ids) {
        return lookup(typeId, "source", ids);
    }

    public Lookup primaryKeys(UUID typeId, Collection<String> values) {
        return lookup(typeId, "key", values);
    }

    public Lookup blockingKeys(UUID typeId, Collection<String> plain) {
        return lookup(typeId, "block", plain);
    }

    private Lookup lookup(UUID typeId, String purpose, Collection<String> values) {
        Map<String, String> originals = new HashMap<>();
        List<Key> searchable = keys.searchable();
        for (String value : values) {
            if (value == null) continue;
            originals.put(value, value);
            for (Key key : searchable) originals.put(HASHED + hash(key, typeId + "|" + purpose + "|" + value), value);
        }
        return new Lookup(originals);
    }

    // Opening ----------------------------------------------------------------------------------------

    /** Properties as people see them. */
    public JsonNode open(JsonNode stored) {
        if (!(stored instanceof ObjectNode properties)) return stored;
        ObjectNode opened = null;
        for (Map.Entry<String, JsonNode> e : properties.properties()) {
            if (!isSealed(e.getValue())) continue;
            if (opened == null) opened = properties.deepCopy();
            opened.set(e.getKey(), mapper.readTree(decrypt(e.getValue().path(SEALED).stringValue(), e.getKey())));
        }
        return opened == null ? properties : opened;
    }

    /** Quick check on the text of a document. It can be wrong in one direction: false means that nothing is encrypted. */
    public boolean mayHoldSealed(String json) {
        return json.contains(SEALED) || json.contains(TEXT);
    }

    /** Properties as they come from a JSON column; null stays null. */
    public JsonNode read(String json) {
        return json == null ? null : open(mapper.readTree(json));
    }

    static boolean isSealed(JsonNode value) {
        return value.isObject() && value.path(SEALED).isString();
    }

    static boolean isSealed(String text) {
        return text.startsWith(TEXT);
    }

    /** Whether {@link Sealer#trace} would leave the text as it is. */
    static boolean isTrace(String text) {
        return text == null || text.matches(TRACE + "[A-Za-z0-9_-]{22}");
    }

    // Texts, documents and files ------------------------------------------------------------------------

    /** Encrypts a text that can name people anywhere, such as a conversation. */
    public String sealText(String text) {
        return text == null ? null : TEXT + encrypt(text, "text");
    }

    public String openText(String stored) {
        return stored == null || !isSealed(stored) ? stored : decrypt(stored.substring(TEXT.length()), "text");
    }

    public ObjectNode sealDocument(JsonNode document) {
        return document == null ? null : JsonNodeFactory.instance.objectNode().put(SEALED, encrypt(document.toString(), "document"));
    }

    public JsonNode openDocument(String json) {
        if (json == null) return null;
        JsonNode stored = mapper.readTree(json);
        return isSealed(stored) && stored.size() == 1 ? mapper.readTree(decrypt(stored.path(SEALED).stringValue(), "document")) : stored;
    }

    /** The readable text of a column, however it is encrypted. */
    public String openAny(String stored) {
        return stored == null || !mayHoldSealed(stored) ? stored : isSealed(stored) ? openText(stored) : open(openDocument(stored)).toString();
    }

    /** @param keyVersion has to be stored next to the content */
    public record SealedBytes(int keyVersion, byte[] content) {}

    public SealedBytes sealBytes(byte[] content, String context) {
        Key key = keys.active();
        return new SealedBytes(key.version(), crypt(Cipher.ENCRYPT_MODE, key, content, context));
    }

    /** @param keyVersion null if the content is stored in clear */
    public byte[] openBytes(byte[] content, Integer keyVersion, String context) {
        return keyVersion == null ? content : crypt(Cipher.DECRYPT_MODE, keys.version(keyVersion), content, context);
    }

    // Upkeep -----------------------------------------------------------------------------------------

    /** Whether something is stored under another key than the active one. */
    boolean outdated(String sealed) {
        return version(isSealed(sealed) ? sealed.substring(TEXT.length()) : sealed) != keys.active().version();
    }

    /** Whether properties are stored in another form than {@link Sealer#seal} would give them now. */
    public boolean outdated(Sealer sealer, JsonNode stored) {
        if (!stored.isObject()) return false;
        for (Map.Entry<String, JsonNode> e : stored.properties()) {
            boolean sealed = isSealed(e.getValue());
            if (sealed != (sealer.covers(e.getKey()) && !e.getValue().isNull())) return true;
            if (sealed && outdated(e.getValue().path(SEALED).stringValue())) return true;
        }
        return false;
    }

    // --------------------------------------------------------------------------------------------------

    private String encrypt(String text, String context) {
        Key key = keys.active();
        return key.version() + ":" + Base64.getEncoder().encodeToString(crypt(Cipher.ENCRYPT_MODE, key, text.getBytes(StandardCharsets.UTF_8), context));
    }

    private String decrypt(String sealed, String context) {
        byte[] content = Base64.getDecoder().decode(sealed.substring(sealed.indexOf(':') + 1));
        return new String(crypt(Cipher.DECRYPT_MODE, keys.version(version(sealed)), content, context), StandardCharsets.UTF_8);
    }

    private static int version(String sealed) {
        return Integer.parseInt(sealed, 0, sealed.indexOf(':'), 10);
    }

    /** AES-256-GCM. The context is authenticated: a value cannot be moved to another workspace or another property. */
    private static byte[] crypt(int mode, Key key, byte[] input, String context) {
        try {
            byte[] iv = new byte[IV];
            if (mode == Cipher.ENCRYPT_MODE) RANDOM.nextBytes(iv);
            else System.arraycopy(input, 0, iv, 0, IV);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key.encryption(), new GCMParameterSpec(128, iv));
            cipher.updateAAD((TenantContext.getTenantId() + "|" + context).getBytes(StandardCharsets.UTF_8));
            if (mode == Cipher.DECRYPT_MODE) return cipher.doFinal(input, IV, input.length - IV);
            return ByteBuffer.allocate(IV + input.length + 16).put(iv).put(cipher.doFinal(input)).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(mode == Cipher.ENCRYPT_MODE ? "A value could not be encrypted" : "A stored value could not be decrypted", e);
        }
    }

    /** 128 bits are enough to tell values apart. */
    private static String hash(Key key, String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(TenantKeys.hmac(key.index(), text), 16));
    }

    /** Equal values have equal texts: 1.0 and 1 are the same number. */
    private static String comparable(JsonNode value) {
        return value.isNumber() ? value.decimalValue().stripTrailingZeros().toPlainString() : value.asString();
    }
}
