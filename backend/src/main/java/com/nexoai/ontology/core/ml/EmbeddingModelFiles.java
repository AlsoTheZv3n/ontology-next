package com.nexoai.ontology.core.ml;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Locates the ONNX export of all-MiniLM-L6-v2 on disk.
 *
 * Production images ship the files and point {@code nexo.ml.model-path} at them. For local
 * development the files can be downloaded once, at startup, from a pinned revision; every
 * download is verified against a known SHA-256 before it is used.
 */
@Slf4j
final class EmbeddingModelFiles {

    private static final String REVISION = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41";
    private static final String BASE_URL =
            "https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/resolve/" + REVISION + "/";

    private record RemoteFile(String remotePath, String localName, String sha256) {}

    private static final List<RemoteFile> FILES = List.of(
            new RemoteFile("onnx/model.onnx", "model.onnx",
                    "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452"),
            new RemoteFile("tokenizer.json", "tokenizer.json",
                    "be50c3628f2bf5bb5e3a7f17b1f74611b2561a3a27eeab05e5aa30f411572037"));

    private EmbeddingModelFiles() {}

    /** Verifies that a directory contains everything the model needs. */
    static Path requireComplete(Path dir) throws IOException {
        for (RemoteFile f : FILES) {
            if (!Files.isRegularFile(dir.resolve(f.localName()))) {
                throw new IOException("Missing " + f.localName() + " in model directory " + dir);
            }
        }
        return dir;
    }

    static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home"), ".cache", "nexo", "all-MiniLM-L6-v2");
    }

    /** Downloads the files that are not in {@code dir} yet. */
    static Path downloadInto(Path dir) throws IOException {
        Files.createDirectories(dir);
        for (RemoteFile f : FILES) {
            Path target = dir.resolve(f.localName());
            if (Files.isRegularFile(target)) continue;
            log.info("Downloading embedding model file {} (revision {})", f.localName(), REVISION);
            Path tmp = Files.createTempFile(dir, f.localName(), ".part");
            try {
                String actual = download(URI.create(BASE_URL + f.remotePath()), tmp);
                if (!actual.equals(f.sha256())) {
                    throw new IOException("Checksum mismatch for " + f.localName() + ": " + actual);
                }
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        return dir;
    }

    private static String download(URI uri, Path target) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(uri.toURL().openStream(), digest)) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
