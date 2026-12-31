package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.MiniJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.github.potjerodekool.nabu.security.MiniJson.array;
import static io.github.potjerodekool.nabu.security.MiniJson.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SupplyTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    @TempDir
    Path dir;

    private Path project;
    private Path keys;

    private void setUp() throws Exception {
        project = Files.createDirectories(dir.resolve("project"));
        keys = Files.createDirectories(dir.resolve("keys"));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n");
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core/module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact com.google.guava:guava:32.1.3-jre compile " + "1".repeat(64) + "\n");
    }

    private record Out(int code, String out, String err) {
    }

    private Out command(final String name, final Map<String, String> env, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = SupplyCommand.run(name, List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), env, NOW, "0.1.0");
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void signingWithCosignNeedsTheInstalledCosignAndSignsNothingWithoutIt() throws Exception {
        setUp();
        keygen();
        final var file = Files.writeString(dir.resolve("app.jar"), "bytes");
        final var result = command("sign", Map.of(), file.toString(), "--cosign", keys.resolve("release.key").toString(),
                "--key", keys.resolve("release.key").toString(), "--project", project.toString());
        assertEquals(1, result.code(), result.out());
        assertTrue(result.err().contains("cosign is not installed"), result.err());
        assertFalse(Files.exists(dir.resolve("app.jar.nabu-sig")), "no half a signature");
    }

    private String keygen() {
        final var result = command("keygen", Map.of(), "--private", keys.resolve("release.key").toString(), "--public", keys.resolve("release.pub").toString(),
                "--project", project.toString());
        assertEquals(0, result.code(), result.err());
        return KeyFiles.readPublic(keys.resolve("release.pub").toString());
    }

    @Test
    void theSignaturesCommandSaysWhichArtifactsHaveOneAndVerifiesNothing() throws Exception {
        setUp();
        final var repo = Files.createDirectories(dir.resolve("repo"));
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact com.google.guava:guava:32.1.3-jre compile " + "1".repeat(64) + "\n"
                + "artifact org.example:plain:1.0 compile " + "2".repeat(64) + "\n"
                + "artifact org.example:old:1.0 compile " + "3".repeat(64) + "\n"
                + "artifact org.example:absent:1.0 test " + "4".repeat(64) + "\n");
        final var guava = Files.createDirectories(repo.resolve("com/google/guava/guava/32.1.3-jre"));
        Files.writeString(guava.resolve("guava-32.1.3-jre.jar"), "x");
        Files.writeString(guava.resolve("guava-32.1.3-jre.jar.asc"), "-----BEGIN PGP SIGNATURE-----\n");   // not checked: only that it is there
        final var plain = Files.createDirectories(repo.resolve("org/example/plain/1.0"));
        Files.writeString(plain.resolve("plain-1.0.jar"), "x");
        Files.writeString(plain.resolve("plain-1.0.jar.asc.none"), "");
        final var old = Files.createDirectories(repo.resolve("org/example/old/1.0"));
        Files.writeString(old.resolve("old-1.0.jar"), "x");

        final var entries = SignatureReport.of(project, repo);
        assertEquals(SignatureReport.State.SIGNATURE, entries.get(0).state());
        assertEquals("pkg:maven/com.google.guava/guava@32.1.3-jre", entries.get(0).purl());
        assertEquals(SignatureReport.State.NONE, entries.get(1).state());
        assertEquals(SignatureReport.State.UNKNOWN, entries.get(2).state());
        assertEquals(SignatureReport.State.UNKNOWN, entries.get(3).state(), "a file that is not in the repository is not looked at");

        final var result = command("signatures", Map.of(), "--project", project.toString(), "--repository", repo.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("4 artifacts in nabu.lock: 1 with a signature of the repository, 1 without, 2 not looked at"), result.out());
        assertTrue(result.out().contains("Nothing is verified"), result.out());
        assertTrue(result.out().contains("pkg:maven/org.example/plain@1.0"), result.out());
        assertFalse(result.out().contains("pkg:maven/com.google.guava/guava@32.1.3-jre"), "a signed artifact is not listed");
    }

    @Test
    void theSignaturesCommandWithoutALockOrWithABadOption() throws Exception {
        setUp();
        Files.delete(project.resolve("nabu.lock"));
        final var none = command("signatures", Map.of(), "--project", project.toString(), "--repository", dir.toString());
        assertEquals(0, none.code());
        assertTrue(none.out().contains("no artifacts"), none.out());
        assertEquals(2, command("signatures", Map.of(), "--bogus").code());
    }

    @Test
    void aJarAndAnSbomRoundTripWithATestKey() throws Exception {
        setUp();
        final var publicKey = keygen();
        final var jar = Files.write(dir.resolve("core.jar"), "jar bytes".getBytes(StandardCharsets.UTF_8));
        final var sbom = Files.writeString(dir.resolve("core.cdx.json"), "{\"bomFormat\":\"CycloneDX\"}");
        for (final var file : List.of(jar, sbom)) {
            final var signed = command("sign", Map.of(), file.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString());
            assertEquals(0, signed.code(), signed.err());
            assertTrue(Files.exists(Signatures.signatureFile(file)));
            final var verified = command("verify", Map.of(), file.toString(), "--key", publicKey);
            assertEquals(0, verified.code(), verified.err());
            assertTrue(verified.out().contains("VALID"), verified.out());
        }
        final var audit = Files.readAllLines(new io.github.potjerodekool.nabu.security.audit.AuditLog(dir.resolve("home")).file());
        assertEquals(2, audit.size(), audit.toString());
        assertTrue(audit.getFirst().contains("\"signature\"") && audit.getFirst().contains("\"core.jar\""), audit.getFirst());
    }

    @Test
    void aChangedFileFailsAndSoDoesAChangedSignature() throws Exception {
        setUp();
        final var publicKey = keygen();
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");
        command("sign", Map.of(), jar.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString());

        Files.writeString(jar, "jar bytes!");
        final var changed = command("verify", Map.of(), jar.toString(), "--key", publicKey);
        assertEquals(1, changed.code());
        assertTrue(changed.err().contains("CHANGED"), changed.err());

        Files.writeString(jar, "jar bytes");
        assertEquals(0, command("verify", Map.of(), jar.toString(), "--key", publicKey).code());
        final var sig = Signatures.signatureFile(jar);
        Files.writeString(sig, Files.readString(sig).replace("\"signedAt\": \"2026-12-22T10:00:00Z\"", "\"signedAt\": \"2026-12-23T10:00:00Z\""));
        final var bad = command("verify", Map.of(), jar.toString(), "--key", publicKey);
        assertEquals(1, bad.code());
        assertTrue(bad.err().contains("BAD_SIGNATURE"), bad.err());

        Files.writeString(sig, "not json");
        assertTrue(command("verify", Map.of(), jar.toString(), "--key", publicKey).err().contains("MALFORMED"));
    }

    @Test
    void aSignatureOfAnotherKeyIsNotTrustedAndNeitherIsAnyKeyWhenNoneIsConfigured() throws Exception {
        setUp();
        keygen();
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");
        command("sign", Map.of(), jar.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString());
        final var other = KeyFiles.generate(keys.resolve("other.key"), keys.resolve("other.pub"), project);

        final var untrusted = command("verify", Map.of(), jar.toString(), "--key", other);
        assertEquals(1, untrusted.code());
        assertTrue(untrusted.err().contains("UNTRUSTED") && untrusted.err().contains("not trusted"), untrusted.err());
        // no key at all: the policy of the project has no trusted keys either
        final var none = command("verify", Map.of(), jar.toString(), "--project", project.toString());
        assertEquals(1, none.code());
        assertTrue(none.err().contains("no trusted key is set"), none.err());
    }

    @Test
    void theTrustedKeysOfThePolicyAreUsedWithoutKey() throws Exception {
        setUp();
        final var publicKey = keygen();
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");
        command("sign", Map.of(), jar.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString());
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml"))
                + "\n[security.signing]\ntrusted-keys = [\"" + publicKey + "\"]\n");
        assertEquals(0, command("verify", Map.of(), jar.toString(), "--project", project.toString()).code());
    }

    @Test
    void aRevokedKeyIsNotTrustedAnyMoreByKeyOrByIdAndNotEvenWhenItIsGivenAsTrusted() throws Exception {
        setUp();
        final var publicKey = keygen();
        final var file = Files.writeString(dir.resolve("core.cdx.json"), "{\"bomFormat\":\"CycloneDX\"}");
        assertEquals(0, command("sign", Map.of(), file.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString()).code());
        assertEquals(0, command("verify", Map.of(), file.toString(), "--key", publicKey).code());

        // the policy of the project revokes the key (by the key itself, or by its id); --key does not bring it back
        for (final var revoked : List.of(publicKey, KeyFiles.keyId(publicKey))) {
            Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n[security.signing]\nrevoked-keys = [\"" + revoked + "\"]\n");
            final var result = command("verify", Map.of(), file.toString(), "--key", publicKey, "--project", project.toString());
            assertEquals(1, result.code(), result.out());
            assertTrue(result.err().startsWith("nabu security: REVOKED: ") && result.err().contains("has been revoked"), result.err());
        }
        // another key is not touched by it
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n[security.signing]\nrevoked-keys = [\"0000000000000000\"]\n");
        assertEquals(0, command("verify", Map.of(), file.toString(), "--key", publicKey, "--project", project.toString()).code());
    }

    @Test
    void theRevocationsThatComeWithNabuAreWellFormedAndAreAddedTo() {
        assertTrue(RevokedKeys.official().stream().allMatch(k -> k.startsWith("ed25519:") || k.matches("[0-9a-f]{16}")));
        assertEquals(java.util.Set.of("x", "y"), RevokedKeys.with(java.util.Set.of("x", "y")).stream().filter(k -> k.length() == 1).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void aMissingSignatureIsSaid() throws Exception {
        setUp();
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");
        final var result = command("verify", Map.of(), jar.toString(), "--key", keygen());
        assertEquals(1, result.code());
        assertTrue(result.err().contains("MISSING") && result.err().contains("has no signature"), result.err());
    }

    @Test
    void thePrivateKeyNeverAppearsInTheOutputAndIsNotTakenFromTheProject() throws Exception {
        setUp();
        keygen();
        final var text = Files.readString(keys.resolve("release.key"));
        final var secret = text.split("\\R")[1];
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");

        final var signed = command("sign", Map.of(), jar.toString(), "--key", keys.resolve("release.key").toString(), "--project", project.toString());
        assertFalse(signed.out().contains(secret) || signed.err().contains(secret));
        assertFalse(Files.readString(Signatures.signatureFile(jar)).contains(secret));

        // a key file inside the project, or in a directory with .git, is refused and its content is not shown
        final var inside = Files.writeString(project.resolve("my.key"), text);
        final var refusedInside = command("sign", Map.of(), jar.toString(), "--key", inside.toString(), "--project", project.toString());
        assertEquals(1, refusedInside.code());
        assertTrue(refusedInside.err().contains("in the project or in a repository"));
        assertFalse(refusedInside.err().contains(secret));
        final var repository = Files.createDirectories(dir.resolve("other-repo/.git")).getParent();
        final var inRepository = Files.writeString(repository.resolve("my.key"), text);
        assertEquals(1, command("sign", Map.of(), jar.toString(), "--key", inRepository.toString(), "--project", project.toString()).code());
        // and keygen does not write one there
        final var generated = command("keygen", Map.of(), "--private", project.resolve("new.key").toString(), "--public", keys.resolve("new.pub").toString(),
                "--project", project.toString());
        assertEquals(1, generated.code());
        assertFalse(Files.exists(project.resolve("new.key")));
    }

    @Test
    void theKeyCanComeFromAnEnvironmentVariableAndABrokenOneIsNotShown() throws Exception {
        setUp();
        final var publicKey = keygen();
        final var jar = Files.writeString(dir.resolve("core.jar"), "jar bytes");
        final var env = Map.of("RELEASE_KEY", Files.readString(keys.resolve("release.key")));
        assertEquals(0, command("sign", env, jar.toString(), "--key", "env:RELEASE_KEY", "--project", project.toString()).code());
        assertEquals(0, command("verify", Map.of(), jar.toString(), "--key", publicKey).code());

        final var broken = command("sign", Map.of("RELEASE_KEY", "SECRETSECRETSECRET"), jar.toString(), "--key", "env:RELEASE_KEY", "--project", project.toString());
        assertEquals(1, broken.code());
        assertFalse(broken.err().contains("SECRETSECRETSECRET"));
        assertTrue(command("sign", Map.of(), jar.toString(), "--key", "env:NOT_SET", "--project", project.toString()).err().contains("is not set"));
        assertTrue(command("sign", Map.of(), jar.toString(), "--key", "keychain:not a name", "--project", project.toString()).err().contains("the name of a keychain entry"));   // the keychain of the system is not asked
    }

    @Test
    void keygenDoesNotOverwrite() throws Exception {
        setUp();
        keygen();
        final var again = command("keygen", Map.of(), "--private", keys.resolve("release.key").toString(), "--public", keys.resolve("again.pub").toString(),
                "--project", project.toString());
        assertEquals(1, again.code());
        assertTrue(again.err().contains("not overwriting"));
    }

    @Test
    void theProvenanceSaysWhatWasBuiltFromWhatAndMarksWhatItDoesNotKnow() throws Exception {
        setUp();
        final var jar = Files.createDirectories(project.resolve("core/target/nabu")).resolve("com.example.core-1.0.0.jar");
        Files.writeString(jar, "jar bytes");
        final var result = command("provenance", Map.of("SOURCE_DATE_EPOCH", "1766404800"), "--project", project.toString());
        assertEquals(0, result.code(), result.err());
        final var root = object(MiniJson.parse(Files.readString(project.resolve("target/nabu/security/com.example.core.provenance.json"))));
        assertEquals("nabu-provenance/1", root.get("format"));
        final var subject = object(root.get("subject"));
        assertEquals("com.example.core", subject.get("module"));
        final var artifact = object(array(subject.get("artifacts")).get(0));
        assertEquals("core/target/nabu/com.example.core-1.0.0.jar", artifact.get("path"));
        assertEquals(Signatures.sha256(jar), artifact.get("sha256"));
        assertEquals("1766404800", object(root.get("parameters")).get("SOURCE_DATE_EPOCH"));
        assertEquals("0.1.0", object(root.get("builder")).get("version"));
        final var dependency = object(array(object(root.get("materials")).get("dependencies")).get(0));
        assertEquals("pkg:maven/com.google.guava/guava@32.1.3-jre", dependency.get("purl"));
        assertEquals("1".repeat(64), dependency.get("sha256"));
        // the temporary directory is not a git repository: what git would say is not made up
        assertEquals("unknown", object(root.get("source")).get("revision"));
        assertEquals("unknown", object(root.get("source")).get("vcs"));
    }

    @Test
    void theProvenanceSaysWhenThereIsNoJarAndNeedsALock() throws Exception {
        setUp();
        command("provenance", Map.of(), "--project", project.toString());
        final var root = object(MiniJson.parse(Files.readString(project.resolve("target/nabu/security/com.example.core.provenance.json"))));
        assertTrue(array(object(root.get("subject")).get("artifacts")).isEmpty());
        assertTrue(((String) object(root.get("subject")).get("note")).contains("has not been built"));
        Files.delete(project.resolve("nabu.lock"));
        assertTrue(command("provenance", Map.of(), "--project", project.toString()).err().contains("run nabu build first"));
    }

    @Test
    void twoJarsWithTheSameBytesDoNotDifferAndOtherJarsSayWhere() throws Exception {
        final var a = jar(dir.resolve("a.jar"), "x.txt", "one", 1000L);
        final var b = jar(dir.resolve("b.jar"), "x.txt", "one", 1000L);
        assertTrue(JarDiff.compare(a, b).isEmpty());
        final var content = jar(dir.resolve("c.jar"), "x.txt", "two", 1000L);
        assertTrue(JarDiff.compare(a, content).get(0).startsWith("x.txt differs"), JarDiff.compare(a, content).toString());
        final var time = jar(dir.resolve("d.jar"), "x.txt", "one", 5_000_000_000L);
        assertTrue(JarDiff.compare(a, time).get(0).startsWith("x.txt differs"), JarDiff.compare(a, time).toString());
        final var name = jar(dir.resolve("e.jar"), "y.txt", "one", 1000L);
        final var differences = JarDiff.compare(a, name);
        assertTrue(differences.contains("only in the first build: x.txt") && differences.contains("only in the second build: y.txt"), differences.toString());
    }

    private static Path jar(final Path file, final String entry, final String content, final long time) throws Exception {
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            final var e = new ZipEntry(entry);
            e.setTime(time);
            zip.putNextEntry(e);
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }

    @Test
    void theCommandLineIsChecked() {
        assertEquals(2, command("keygen", Map.of()).code());
        assertEquals(2, command("sign", Map.of()).code());
        assertEquals(2, command("verify", Map.of()).code());
        assertEquals(2, command("provenance", Map.of(), "--bogus").code());
        assertThrows(SupplyException.class, () -> KeyFiles.parsePublic("rsa:xyz"));
        assertEquals(Set.of(), Set.of());
    }
}
