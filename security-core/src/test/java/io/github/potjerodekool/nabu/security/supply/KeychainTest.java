package io.github.potjerodekool.nabu.security.supply;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code keychain:NAME} (#289). The programs of the systems are replaced here; a real keychain is not touched. */
class KeychainTest {

    @TempDir
    Path dir;

    /** A keychain in memory. */
    private static final class Memory implements Keychain {
        private final Map<String, String> entries = new HashMap<>();

        @Override
        public String read(final String name) {
            return entries.get(name);
        }

        @Override
        public void write(final String name, final String secret) {
            entries.put(name, secret);
        }
    }

    @Test
    void aSecretForAToolIsKeptAndReadButASigningKeyIsNeitherGivenOutNorReplaced() {
        final var keychain = new Memory();
        final var out = new java.io.ByteArrayOutputStream();
        final var err = new java.io.ByteArrayOutputStream();
        final var printOut = new java.io.PrintStream(out, true, StandardCharsets.UTF_8);
        final var printErr = new java.io.PrintStream(err, true, StandardCharsets.UTF_8);

        assertEquals(0, SupplyCommand.credential(List.of("set", "keychain:nvd"), printOut, printErr, keychain, () -> "1234-abcd\n"), err.toString(StandardCharsets.UTF_8));
        assertEquals("1234-abcd", KeyFiles.readSecret("keychain:nvd", Map.of(), keychain));
        assertFalse((out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)).contains("1234-abcd"), "the secret is not shown");
        assertEquals("x", KeyFiles.readSecret("env:NVD", Map.of("NVD", "x"), keychain));
        assertTrue(assertThrows(SupplyException.class, () -> KeyFiles.readSecret("keychain:absent", Map.of(), keychain)).getMessage().contains("credential set keychain:absent"));
        assertThrows(SupplyException.class, () -> SupplyCommand.credential(List.of("set", "keychain:nvd"), printOut, printErr, keychain, () -> "two words"));
        assertEquals(2, SupplyCommand.credential(List.of("set", "keychain:nvd", "value-as-argument"), printOut, printErr, keychain, () -> "y"));
        assertEquals(1, SupplyCommand.credential(List.of("set", "keychain:nvd"), printOut, printErr, keychain, () -> ""));

        KeyFiles.generateInKeychain("release", dir.resolve("key.pub"), keychain);
        final var signingKey = keychain.entries.get("release");
        assertTrue(assertThrows(SupplyException.class, () -> KeyFiles.readSecret("keychain:release", Map.of(), keychain)).getMessage().contains("signing key"));
        assertThrows(SupplyException.class, () -> KeyFiles.readSecret("env:K", Map.of("K", signingKey), keychain));
        assertThrows(SupplyException.class, () -> SupplyCommand.credential(List.of("set", "keychain:release"), printOut, printErr, keychain, () -> "z"));
        assertEquals(signingKey, keychain.entries.get("release"));
    }

    @Test
    void aKeyInTheKeychainSignsAndIsNeverReplaced() throws Exception {
        final var keychain = new Memory();
        final var publicFile = dir.resolve("key.pub");
        final var publicKey = KeyFiles.generateInKeychain("release", publicFile, keychain);
        assertEquals(publicKey, Files.readString(publicFile).strip());
        assertFalse(keychain.entries.get("release").contains("\n"), "one line, which every keychain can keep");

        final var pair = KeyFiles.loadPrivate("keychain:release", dir, Map.of(), keychain);
        assertEquals(publicKey, pair.publicKey());
        final var file = dir.resolve("artifact.jar");
        Files.writeString(file, "content");
        Signatures.sign(file, pair, java.time.Instant.parse("2026-12-25T00:00:00Z"));
        assertTrue(Files.exists(dir.resolve("artifact.jar.nabu-sig")));

        final var again = assertThrows(SupplyException.class, () -> KeyFiles.generateInKeychain("release", dir.resolve("other.pub"), keychain));
        assertEquals("not overwriting keychain:release", again.getMessage());
        assertFalse(Files.exists(dir.resolve("other.pub")));
    }

    @Test
    void whatIsNotThereOrNotAKeyIsReportedWithoutItsContent() {
        final var keychain = new Memory();
        final var missing = assertThrows(SupplyException.class, () -> KeyFiles.loadPrivate("keychain:none", dir, Map.of(), keychain));
        assertTrue(missing.getMessage().contains("keygen --private keychain:none"), missing.getMessage());
        keychain.entries.put("odd", "hunter2 is not base64!");
        final var odd = assertThrows(SupplyException.class, () -> KeyFiles.loadPrivate("keychain:odd", dir, Map.of(), keychain));
        assertFalse(odd.getMessage().contains("hunter2"), odd.getMessage());
        keychain.entries.put("other", Base64.getEncoder().encodeToString("hunter2".getBytes(StandardCharsets.UTF_8)));
        assertFalse(assertThrows(SupplyException.class, () -> KeyFiles.loadPrivate("keychain:other", dir, Map.of(), keychain)).getMessage().contains("hunter2"));
        for (final var name : List.of("a b", "-x", "a;rm", "a'b", "")) {
            assertThrows(SupplyException.class, () -> KeyFiles.loadPrivate("keychain:" + name, dir, Map.of(), keychain), name);
        }
    }

    @Test
    void theSecretGoesToTheProgramOfTheSystemOnItsInputAndTheProgramIsNamedByItsFullPath() throws Exception {
        final var secret = "c2VjcmV0";
        for (final var os : List.of("Windows 11", "Mac OS X", "Linux")) {
            final var commands = new ArrayList<Keychain.Command>();
            final var keychain = Keychain.of(os, command -> {
                commands.add(command);
                return new Keychain.Outcome(0, secret + "\n", false);
            });
            keychain.write("release", secret);
            assertEquals(secret, keychain.read("release"), os);
            for (final var command : commands) {
                assertFalse(String.join(" ", command.arguments()).contains(secret), os + " has the secret in an argument");
                final var program = command.arguments().get(0);
                assertTrue(program.startsWith("/") || program.matches("[A-Za-z]:\\\\.*"), os + " runs " + program);
            }
            assertTrue(commands.get(0).input().contains(secret), os);
        }
    }

    /** Against the keychain of this machine, with a name of its own that is removed again. CI runs it; on a desktop it is asked for. */
    @Test
    @EnabledIfEnvironmentVariable(named = "NABU_TEST_REAL_KEYCHAIN", matches = "true")
    void theKeychainOfThisSystemKeepsAKey() throws Exception {
        final var name = "nabu-test-" + System.nanoTime();
        final var keychain = Keychain.system();
        try {
            assertNull(keychain.read(name));
            final var publicKey = KeyFiles.generateInKeychain(name, dir.resolve("key.pub"), keychain);
            assertEquals(publicKey, KeyFiles.loadPrivate("keychain:" + name, dir, Map.of(), keychain).publicKey());
        } finally {
            remove(name);
        }
        assertNull(keychain.read(name), "removed again");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "NABU_TEST_REAL_KEYCHAIN", matches = "true")
    void theKeychainOfThisSystemKeepsAndReplacesASecretForATool() throws Exception {
        final var name = "nabu-test-" + System.nanoTime();
        final var keychain = Keychain.system();
        try {
            KeyFiles.storeSecret(name, "first-0123", keychain);
            KeyFiles.storeSecret(name, "Ab9+/=._:~@%^-", keychain);
            assertEquals("Ab9+/=._:~@%^-", KeyFiles.readSecret("keychain:" + name, Map.of(), keychain));
        } finally {
            remove(name);
        }
    }

    /** Nabu does not remove keys; the test does it with the program of the system. */
    private static void remove(final String name) throws Exception {
        final var os = System.getProperty("os.name");
        final var command = os.startsWith("Windows") ? List.of("cmdkey", "/delete:nabu:" + name)
                : os.startsWith("Mac") ? List.of("/usr/bin/security", "delete-generic-password", "-s", "nabu", "-a", name)
                : List.of("secret-tool", "clear", "service", "nabu", "name", name);
        new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    @Test
    void anErrorOfSecretToolIsNotReadAsNoSuchKey() {
        final var keychain = Keychain.of("Linux", command -> new Keychain.Outcome(1, "", true));
        assertThrows(SupplyException.class, () -> keychain.read("x"));
    }

    @Test
    void notFoundIsNullAndAnyOtherFailureDoesNotShowWhatTheProgramSaid() {
        final Map<String, Integer> notFound = Map.of("Windows 11", 3, "Mac OS X", 44, "Linux", 1);
        notFound.forEach((os, exit) -> assertNull(Keychain.of(os, command -> new Keychain.Outcome(exit, "", false)).read("x"), os));
        for (final var os : notFound.keySet()) {
            final var failure = assertThrows(SupplyException.class, () -> Keychain.of(os, command -> new Keychain.Outcome(5, "hunter2", true)).read("x"), os);
            assertFalse(failure.getMessage().contains("hunter2"), failure.getMessage());
            final var absent = assertThrows(SupplyException.class, () -> Keychain.of(os, command -> {
                throw new IOException("Cannot run program");
            }).read("x"), os);
            assertTrue(absent.getMessage().startsWith("cannot use the keychain"), absent.getMessage());
        }
    }
}
