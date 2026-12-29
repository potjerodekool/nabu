package io.github.potjerodekool.nabu.security.supply;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Signatures with ECDSA P-256, the algorithm of a key on a token; with a token of SoftHSM where there is one ({@code pkcs11.yml}). */
class Pkcs11SigningTest {

    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");

    @TempDir
    Path dir;

    private static KeyPair ec(final String curve) throws Exception {
        final var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    @Test
    void anEcdsaSignatureVerifiesAndAChangedFileDoesNot() throws Exception {
        final var keys = ec("secp256r1");
        final var publicText = KeyFiles.ecdsaText(keys.getPublic());
        final var file = Files.writeString(dir.resolve("app.jar"), "bytes");
        final var signature = Signatures.sign(file, new KeyFiles.Pair(keys.getPrivate(), publicText), NOW);

        assertTrue(Files.readString(signature).contains("ECDSA-P256"));
        assertEquals(Signatures.Status.VALID, Signatures.verify(file, null, Set.of(publicText)).status());
        assertEquals(Signatures.Status.UNTRUSTED, Signatures.verify(file, null, Set.of()).status());
        assertEquals(Signatures.Status.REVOKED, Signatures.verify(file, null, Set.of(publicText), Set.of(publicText)).status());

        Files.writeString(file, "other bytes");
        assertEquals(Signatures.Status.CHANGED, Signatures.verify(file, null, Set.of(publicText)).status());
    }

    @Test
    void theAlgorithmOfTheFileHasToBeThatOfTheKey() throws Exception {
        final var keys = ec("secp256r1");
        final var publicText = KeyFiles.ecdsaText(keys.getPublic());
        final var file = Files.writeString(dir.resolve("app.jar"), "bytes");
        final var signature = Signatures.sign(file, new KeyFiles.Pair(keys.getPrivate(), publicText), NOW);
        Files.writeString(signature, Files.readString(signature).replace("ECDSA-P256", "Ed25519"));

        assertEquals(Signatures.Status.MALFORMED, Signatures.verify(file, null, Set.of(publicText)).status());
    }

    @Test
    void anotherCurveIsRefused() throws Exception {
        final var keys = ec("secp384r1");
        assertThrows(SupplyException.class, () -> KeyFiles.ecdsaText(keys.getPublic()));
    }

    @Test
    void aConfigurationInTheProjectIsRefused() throws Exception {
        final var project = Files.createDirectories(dir.resolve("project"));
        final var configuration = Files.writeString(project.resolve("pkcs11.cfg"), "name = x\nlibrary = /nowhere\n");

        final var error = assertThrows(SupplyException.class,
                () -> Pkcs11Keys.load(configuration, "release", "env:PIN", project, Map.of("PIN", "123456")));
        assertTrue(error.getMessage().contains("outside"), error.getMessage());
    }

    @Test
    void aKeyOnATokenSigns() throws Exception {
        final var library = System.getenv("NABU_TEST_PKCS11_LIBRARY");
        assumeTrue(library != null && System.getenv("SOFTHSM2_CONF") != null, "no SoftHSM token here (NABU_TEST_PKCS11_LIBRARY, SOFTHSM2_CONF)");
        final var label = "nabu-" + UUID.randomUUID().toString().substring(0, 8);
        final var made = run(Map.of(), "softhsm2-util", "--init-token", "--free", "--label", label, "--pin", "123456", "--so-pin", "123456");
        // SoftHSM moves a new token to a slot of its own and says which
        final var slot = Pattern.compile("reassigned to slot (\\d+)").matcher(made);
        assertTrue(slot.find(), made);
        final var configuration = Files.writeString(dir.resolve("pkcs11.cfg"), "name = nabu\nlibrary = " + library + "\nslot = " + slot.group(1) + "\n");
        run(Map.of("PIN", "123456"), Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-storetype", "PKCS11",
                "-keystore", "NONE", "-providerClass", "sun.security.pkcs11.SunPKCS11", "-providerArg", configuration.toString(), "-keyalg", "EC",
                "-groupname", "secp256r1", "-alias", "release", "-dname", "CN=nabu test", "-storepass:env", "PIN");
        final var project = Files.createDirectories(dir.resolve("project"));
        final var file = Files.writeString(dir.resolve("app.jar"), "bytes");

        final var wrong = sign(Map.of("PIN", "654321"), file, configuration, project);
        assertFalse(wrong.startsWith("0\n"), wrong);
        assertFalse(wrong.contains("654321"), "the PIN is in a message: " + wrong);
        assertFalse(Files.exists(Signatures.signatureFile(file)));

        final var signed = sign(Map.of("PIN", "123456"), file, configuration, project);
        assertTrue(signed.startsWith("0\n"), signed);
        final var publicKey = Pattern.compile("ecdsa-p256:[A-Za-z0-9+/=]+").matcher(signed);
        assertTrue(publicKey.find(), signed);
        assertEquals(Signatures.Status.VALID, Signatures.verify(file, null, Set.of(publicKey.group())).status());
    }

    /** The exit code on the first line, then all that was said. */
    private String sign(final Map<String, String> environment, final Path file, final Path configuration, final Path project) {
        final var output = new ByteArrayOutputStream();
        final var stream = new PrintStream(output, true, StandardCharsets.UTF_8);
        int code;
        try {
            code = SupplyCommand.run("sign", List.of(file.toString(), "--pkcs11", configuration.toString(), "--alias", "release", "--pin", "env:PIN",
                    "--project", project.toString()), stream, stream, dir.resolve("home"), environment, NOW, "0.1.0");
        } catch (final SupplyException e) {
            stream.println(e.getMessage());
            code = 1;
        }
        return code + "\n" + output.toString(StandardCharsets.UTF_8);
    }

    private static String run(final Map<String, String> environment, final String... command) throws Exception {
        final var builder = new ProcessBuilder(new ArrayList<>(List.of(command))).redirectErrorStream(true);
        builder.environment().putAll(environment);
        final var process = builder.start();
        final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}
