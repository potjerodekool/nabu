package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.pgp.PgpVerifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;

/**
 * The public keys that a person has fetched, one file per primary key: {@code <nabu home>/keys/<fingerprint>.asc}. It lives outside every project: a
 * key is not something to commit, the pin in {@code nabu.lock} is. A key in the store is not trusted for anything; only a pin makes it count.
 */
public final class KeyStore {

    private final Path directory;

    public KeyStore(final Path nabuHome) {
        this.directory = nabuHome.resolve("keys");
    }

    private Path file(final String fingerprint) {
        final var normal = PgpVerifier.normalizeFingerprint(fingerprint);
        if (normal == null) {
            throw new IllegalArgumentException("not a full fingerprint: " + fingerprint);
        }
        return directory.resolve(normal + ".asc");
    }

    /** The data of the key, or null if it is not in the store. */
    public byte[] read(final String fingerprint) throws IOException {
        final var file = file(fingerprint);
        return Files.isRegularFile(file) && !Files.isSymbolicLink(file) ? Files.readAllBytes(file) : null;
    }

    /** Stores the data of the key, replacing what was there. */
    public void write(final String fingerprint, final byte[] data) throws IOException {
        final var file = file(fingerprint);
        Files.createDirectories(directory);
        final var temp = file.resolveSibling(file.getFileName() + ".part");
        try {
            Files.write(temp, data);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * When the data of the key was last fetched or refreshed (what the file says), or null if it is not in the store. A revocation that the key has had since is
     * not in this data: the build is offline, so only {@code refresh} learns of it, and this date says how long ago that was.
     */
    public java.time.Instant fetchedAt(final String fingerprint) throws IOException {
        final var file = file(fingerprint);
        return Files.isRegularFile(file) && !Files.isSymbolicLink(file) ? Files.getLastModifiedTime(file).toInstant() : null;
    }

    /** The fingerprints of the keys in the store, sorted. */
    public List<String> list() throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".asc")).map(n -> n.substring(0, n.length() - 4))
                    .filter(n -> PgpVerifier.normalizeFingerprint(n) != null).sorted().toList();
        }
    }
}
