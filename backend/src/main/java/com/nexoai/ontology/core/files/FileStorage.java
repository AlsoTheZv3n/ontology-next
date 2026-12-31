package com.nexoai.ontology.core.files;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import com.nexoai.ontology.core.tenant.TenantContext;
import com.nexoai.ontology.core.vault.FieldVault;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Files of a tenant: uploads for connectors and finished exports. They live in the database, under the
 * same isolation and in the same backup as the rest of the tenant's data, and are read and written in
 * chunks, so the size of a file does not matter for memory. The content is encrypted, because it can name people.
 */
@Service
public class FileStorage {

    public enum Purpose { UPLOAD, EXPORT }

    public record StoredFile(UUID id, Purpose purpose, String name, String contentType, long size, String sha256,
                             Instant createdAt, Instant expiresAt) {}

    /** Writes content; an exception discards the file. */
    @FunctionalInterface
    public interface Content {
        void writeTo(OutputStream out) throws IOException;
    }

    private static final int CHUNK = 1024 * 1024;

    private final JdbcTemplate jdbc;
    private final FieldVault vault;
    private final long maxUpload;

    public FileStorage(JdbcTemplate jdbc, FieldVault vault, @Value("${nexo.files.max-upload-size:100MB}") DataSize maxUpload) {
        this.jdbc = jdbc;
        this.vault = vault;
        this.maxUpload = maxUpload.toBytes();
    }

    /** An upload that nothing refers to is deleted after a week. */
    @Transactional
    public StoredFile upload(String name, String contentType, InputStream content) {
        return store(Purpose.UPLOAD, name, contentType, Duration.ofDays(7), maxUpload, content::transferTo);
    }

    @Transactional
    public StoredFile create(Purpose purpose, String name, String contentType, Duration keep, Content content) {
        return store(purpose, name, contentType, keep, Long.MAX_VALUE, content);
    }

    private StoredFile store(Purpose purpose, String name, String contentType, Duration keep, long limit, Content content) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO stored_files (id, purpose, name, content_type, created_by, expires_at)
                VALUES (?, ?, ?, ?, ?, now() + ? * interval '1 second')
                """, id, purpose.name(), cleanName(name), contentType == null || contentType.length() > 100
                ? "application/octet-stream" : contentType, TenantContext.getCurrentUser(), keep.toSeconds());
        MessageDigest digest = sha256();
        ChunkOutput chunks = new ChunkOutput(id, limit);
        try (OutputStream out = new DigestOutputStream(chunks, digest)) {
            content.writeTo(out);
        } catch (IOException e) {
            throw new OntologyException(ErrorCode.INVALID_REQUEST, "The file could not be read: " + e.getMessage(), e);
        }
        jdbc.update("UPDATE stored_files SET size_bytes = ?, sha256 = ? WHERE id = ?", chunks.size,
                HexFormat.of().formatHex(digest.digest()), id);
        return get(id);
    }

    @Transactional(readOnly = true)
    public StoredFile get(UUID id) {
        return jdbc.query("SELECT * FROM stored_files WHERE id = ?", FileStorage::file, id).stream().findFirst()
                .orElseThrow(() -> OntologyException.notFound("File", id));
    }

    @Transactional(readOnly = true)
    public List<StoredFile> list(Purpose purpose) {
        return jdbc.query("SELECT * FROM stored_files WHERE purpose = ? ORDER BY created_at DESC LIMIT 200", FileStorage::file, purpose.name());
    }

    /** The content. Each chunk is fetched when it is needed, inside the tenant that opened the file. */
    public InputStream open(UUID id) {
        get(id);
        return new ChunkInput(id, TenantContext.getTenantId());
    }

    /** Keeps the file until {@link #release} is called. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void retain(UUID id) {
        if (jdbc.update("UPDATE stored_files SET expires_at = NULL WHERE id = ? AND purpose = 'UPLOAD'", id) == 0) {
            throw OntologyException.notFound("File", id);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void release(UUID id) {
        jdbc.update("UPDATE stored_files SET expires_at = now() WHERE id = ?", id);
    }

    @Transactional
    public void delete(UUID id) {
        if (jdbc.queryForObject("SELECT count(*) FROM data_source_definitions WHERE config ->> 'fileId' = ?", Integer.class, id.toString()) > 0) {
            throw new OntologyException(ErrorCode.CONFLICT, "A data source uses this file");
        }
        if (jdbc.update("DELETE FROM stored_files WHERE id = ?", id) == 0) throw OntologyException.notFound("File", id);
    }

    @Transactional
    public int deleteExpired() {
        return jdbc.update("DELETE FROM stored_files WHERE expires_at < now()");
    }

    private static StoredFile file(ResultSet rs, int row) throws SQLException {
        OffsetDateTime expires = rs.getObject("expires_at", OffsetDateTime.class);
        return new StoredFile(rs.getObject("id", UUID.class), Purpose.valueOf(rs.getString("purpose")), rs.getString("name"),
                rs.getString("content_type"), rs.getLong("size_bytes"), rs.getString("sha256"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(), expires == null ? null : expires.toInstant());
    }

    /** The last part of a path, without characters that matter in headers or file systems. */
    static String cleanName(String name) {
        String last = name == null ? "" : name.replace('\\', '/').replaceAll(".*/", "").replaceAll("[\\p{Cntrl}\"<>|:*?]", "").trim();
        if (last.isEmpty() || last.equals(".") || last.equals("..")) return "file";
        return last.length() > 255 ? last.substring(last.length() - 255) : last;
    }

    /** Belongs to an encrypted chunk, so that chunks cannot be exchanged. */
    public static String context(UUID file, int seq) {
        return "file|" + file + "|" + seq;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private final class ChunkOutput extends OutputStream {
        private final UUID file;
        private final long limit;
        private final byte[] buffer = new byte[CHUNK];
        private int used;
        private int seq;
        private long size;

        ChunkOutput(UUID file, long limit) {
            this.file = file;
            this.limit = limit;
        }

        @Override
        public void write(int b) {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            size += length;
            if (size > limit) {
                throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The file is larger than " + limit / (1024 * 1024) + " MB");
            }
            while (length > 0) {
                int part = Math.min(length, CHUNK - used);
                System.arraycopy(bytes, offset, buffer, used, part);
                used += part;
                offset += part;
                length -= part;
                if (used == CHUNK) flushChunk();
            }
        }

        private void flushChunk() {
            FieldVault.SealedBytes sealed = vault.sealBytes(java.util.Arrays.copyOf(buffer, used), context(file, seq));
            jdbc.update("INSERT INTO stored_file_chunks (file_id, seq, content, key_version) VALUES (?, ?, ?, ?)", file, seq++, sealed.content(), sealed.keyVersion());
            used = 0;
        }

        @Override
        public void close() {
            if (used > 0) flushChunk();
        }
    }

    private final class ChunkInput extends InputStream {
        private final UUID file;
        private final UUID tenant;
        private byte[] chunk = new byte[0];
        private int position;
        private int seq;

        ChunkInput(UUID file, UUID tenant) {
            this.file = file;
            this.tenant = tenant;
        }

        private boolean exhausted() {
            while (chunk != null && position == chunk.length) {
                int next = seq++;
                chunk = TenantContext.callAs(tenant, "system:files", () -> jdbc.query(
                        "SELECT content, key_version FROM stored_file_chunks WHERE file_id = ? AND seq = ?",
                        (rs, i) -> vault.openBytes(rs.getBytes(1), rs.getObject(2, Integer.class), context(file, next)), file, next)).stream().findFirst().orElse(null);
                position = 0;
            }
            return chunk == null;
        }

        @Override
        public int read() {
            return exhausted() ? -1 : chunk[position++] & 0xff;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            if (length == 0) return 0;
            if (exhausted()) return -1;
            int part = Math.min(length, chunk.length - position);
            System.arraycopy(chunk, position, target, offset, part);
            position += part;
            return part;
        }
    }
}
