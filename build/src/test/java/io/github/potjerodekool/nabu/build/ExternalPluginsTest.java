package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExternalPluginsTest {

    @TempDir
    Path dir;

    private Path home;
    private Path jar;
    private Path signature;
    private TestPgp.Signer signer;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createDirectories(dir.resolve("home"));
        signer = TestPgp.generate();
        jar = Files.writeString(dir.resolve("plugin.jar"), "the plugin");
        signature = Files.write(dir.resolve("plugin.jar.asc"), signer.sign(Files.readAllBytes(jar), Instant.parse("2025-01-01T00:00:00Z")));
    }

    private ExternalPlugins plugins(final List<String> keys, final Path keyring, final List<String> unverified) {
        return new ExternalPlugins(home, dir, Map.of(), keys, keyring, unverified, false);
    }

    private static void verify(final ExternalPlugins plugins, final Path file, final Path signature) {
        plugins.verify("com.acme", "plugin", "1.0", file, signature);
    }

    private String trusted() {
        return "com.acme=" + signer.fingerprint().toUpperCase();
    }

    @Test
    void aSignatureByATrustedKeyOfTheStore() throws IOException {
        new KeyStore(home).write(signer.fingerprint(), signer.publicKey());
        assertDoesNotThrow(() -> verify(plugins(List.of(trusted()), null, List.of()), jar, signature));
    }

    @Test
    void theKeyMayComeFromAKeyring() throws IOException {
        final Path keyring = Files.write(dir.resolve("keys.asc"), signer.publicKey());
        assertDoesNotThrow(() -> verify(plugins(List.of(trusted()), keyring, List.of()), jar, signature));
    }

    @Test
    void nothingIsTrustedOnFirstUse() throws IOException {
        new KeyStore(home).write(signer.fingerprint(), signer.publicKey());
        final var e = assertThrows(BuildException.class, () -> verify(plugins(List.of(), null, List.of()), jar, signature));
        assertTrue(e.getMessage().contains("no key is trusted for com.acme"), e.getMessage());
        assertTrue(e.getMessage().contains(signer.fingerprint().substring(24)), e.getMessage());
    }

    @Test
    void anotherKeyOrAChangedFileIsRefused() throws IOException {
        final var other = TestPgp.generate();
        new KeyStore(home).write(signer.fingerprint(), signer.publicKey());
        new KeyStore(home).write(other.fingerprint(), other.publicKey());

        assertThrows(BuildException.class, () -> verify(plugins(List.of("com.acme=" + other.fingerprint()), null, List.of()), jar, signature));
        Files.writeString(jar, "something else");
        assertThrows(BuildException.class, () -> verify(plugins(List.of(trusted()), null, List.of()), jar, signature));
    }

    @Test
    void unsignedOnlyWithItsHash() throws IOException {
        assertThrows(BuildException.class, () -> verify(plugins(List.of(trusted()), null, List.of()), jar, null));
        final String listed = "com.acme:plugin:1.0=" + Signatures.sha256(jar);
        assertDoesNotThrow(() -> verify(plugins(List.of(), null, List.of(listed)), jar, null));
        Files.writeString(jar, "something else");
        assertThrows(BuildException.class, () -> verify(plugins(List.of(), null, List.of(listed)), jar, null));
    }

    @Test
    void aTrustedKeyHasANameAndAKey() {
        assertThrows(BuildException.class, () -> plugins(List.of(signer.fingerprint()), null, List.of()));
    }

    @Test
    void theMarketplaceIsNotAskedOffline() {
        final var offline = new ExternalPlugins(home, dir, Map.of(), List.of(), null, List.of(), true);
        assertThrows(BuildException.class, () -> offline.locate("com.acme.marking", "1.0"));
    }
}
