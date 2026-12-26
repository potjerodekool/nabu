package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.BeforeEach;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gate with {@code dependencies.require-signature} (#289, part 2d-3), with real signatures of jspecify 1.0.0 and hamcrest 3.0. */
class GateSignatureTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");
    private static final String JSPECIFY = "41cd49b4ef5876f9e9f691dabac30622339994c4";
    private static final String HAMCREST = "e3a9f95079e84ce201f7cf60bede11eaf1164480";

    @TempDir
    Path dir;

    private Path project;
    private Path home;

    private record Result(int code, String out, String err) {
    }

    private static byte[] resource(final String name) throws Exception {
        return Files.readAllBytes(Path.of(GateSignatureTest.class.getResource("/keys/" + name).toURI()));
    }

    private String put(final String path, final String name, final String jar, final String signature) throws Exception {
        final var directory = Files.createDirectories(home.resolve("repository").resolve(path));
        final var file = Files.write(directory.resolve(name), resource(jar));
        if (signature == null) {
            Files.writeString(directory.resolve(name + ".asc.none"), "");
        } else {
            Files.write(directory.resolve(name + ".asc"), resource(signature));
        }
        return Signatures.sha256(file);
    }

    /** A project whose only dependency is jspecify, signed by the key that is pinned; {@code security} is the policy. */
    private void project(final String security, final boolean withHamcrest) throws Exception {
        project = Files.createDirectories(dir.resolve("project"));
        home = dir.resolve("home");
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n[security]\nprofile = \"standard\"\n[security.analysis]\ndependency-scan = false\n"
                + security);
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core/module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        final var jspecify = put("org/jspecify/jspecify/1.0.0", "jspecify-1.0.0.jar", "jspecify-1.0.0.jar", "jspecify-1.0.0.jar.asc");
        final var hamcrest = put("org/hamcrest/hamcrest/3.0", "hamcrest-3.0.jar", "hamcrest-3.0.jar", "hamcrest-3.0.jar.asc");
        Files.writeString(project.resolve("nabu.lock"), "format 2\npin org.hamcrest " + HAMCREST + "\npin org.jspecify " + JSPECIFY + "\n\nmodule com.example.core\ndeclared " + "a".repeat(64)
                + "\nartifact org.jspecify:jspecify:1.0.0 compile " + jspecify + "\n" + (withHamcrest ? "artifact org.hamcrest:hamcrest:3.0 compile " + hamcrest + "\n" : ""));
        final var store = new KeyStore(home);
        store.write(JSPECIFY, resource("jspecify.key.asc"));
        store.write(HAMCREST, resource("hamcrest.key.asc"));
    }

    private Result gate(final String phase) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = GateCommand.run("gate", List.of(phase, "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), home, Map.of(), NOW, "0.1.0");
        return new Result(code, out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"), err.toString(StandardCharsets.UTF_8));
    }

    @BeforeEach
    void noHome() {
        project = null;
    }

    @Test
    void offChecksNothingAndSaysNothing() throws Exception {
        project("", true);   // the hamcrest signature is bad, and nobody asked
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
        assertFalse(result.out().contains("signature"), result.out());
    }

    /** The bytes of jspecify change, and the lock is brought along: only the signature can tell. */
    private void changeJspecify() throws Exception {
        final var jar = home.resolve("repository/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar");
        final var before = Signatures.sha256(jar);
        Files.write(jar, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace(before, Signatures.sha256(jar)));
    }

    @Test
    void offStillFailsOnASignatureThatContradictsAPinnedKey() throws Exception {
        project("", false);
        changeJspecify();
        final var changed = gate("build");
        assertEquals(1, changed.code(), changed.out());
        assertTrue(changed.out().contains("signature of pkg:maven/org.jspecify/jspecify@1.0.0 does not hold: BAD_SIGNATURE"), changed.out());
        assertEquals(1, SignatureGate.brokenPinnedSignatures(project, home, NOW).size());
        // signed by a key that is not the pinned one
        Files.write(home.resolve("repository/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar.asc"), resource("hamcrest-3.0.jar.asc"));
        assertTrue(gate("build").out().contains("does not hold: NOT_PINNED"));
    }

    @Test
    void offSaysNothingAboutWhatIsMissingOrCannotBeJudged() throws Exception {
        project("", true);   // hamcrest: the key data says that the key had expired
        assertEquals(List.of(), SignatureGate.brokenPinnedSignatures(project, home, NOW));
        // another key than the one here, while a second key that may sign is not here
        Files.write(home.resolve("repository/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar.asc"), resource("hamcrest-3.0.jar.asc"));
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock"))
                .replace("pin org.jspecify " + JSPECIFY + "\n", "pin org.jspecify " + JSPECIFY + "\npin org.jspecify " + "b".repeat(40) + "\n"));
        assertEquals(List.of(), SignatureGate.brokenPinnedSignatures(project, home, NOW));
        assertEquals(0, gate("build").code());
    }

    @Test
    void offLeavesAGroupWithoutAPinAlone() throws Exception {
        project("", false);
        changeJspecify();
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("pin org.jspecify " + JSPECIFY + "\n", ""));
        assertEquals(0, gate("build").code());
    }

    @Test
    void offKeepsToASignatureException() throws Exception {
        project("[[security.dependencies.signature-exceptions]]\nartifact = \"org.jspecify\"\nreason = \"checked by hand\"\nowner = \"dev\"\nexpires = 2027-01-15\n", false);
        changeJspecify();
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
    }

    @Test
    void whenAllIsVerifiedItPassesInEveryMode() throws Exception {
        for (final var mode : List.of("warn", "fail")) {
            project("[security.dependencies]\nrequire-signature = \"" + mode + "\"\n", false);
            final var result = gate("build");
            assertEquals(0, result.code(), result.out());
            assertTrue(result.out().contains("1 of 1 verified"), result.out());
            assertTrue(result.out().contains("build gate: PASS"), result.out());
            deleteProject();
        }
    }

    private void deleteProject() throws Exception {
        try (var walk = Files.walk(dir)) {
            for (final var path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (!path.equals(dir)) {
                    Files.delete(path);
                }
            }
        }
    }

    @Test
    void aKeyThatThePolicyPinsLetsTheGatePassWithoutAPinInTheLock() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n[[security.dependencies.signature-keys]]\ngroup = \"org.jspecify\"\nfingerprint = \"" + JSPECIFY + "\"\n", false);
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("pin org.jspecify " + JSPECIFY + "\n", ""));
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
        assertTrue(result.out().contains("1 of 1 verified"), result.out());
    }

    @Test
    void aKeyOnTheRevocationListOfTheOrganizationFailsTheGateWhateverTheKeyDataSays() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\nrevoked-keys = [\"" + JSPECIFY.toUpperCase() + "\"]\n", false);
        final var result = gate("build");
        assertEquals(1, result.code(), result.out());
        assertTrue(result.out().contains("signature of pkg:maven/org.jspecify/jspecify@1.0.0 does not hold: ") && result.out().contains("on the revocation list of the organization"), result.out());
        // warn: a warning, as for every signature that does not hold
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")).replace("\"fail\"", "\"warn\""));
        final var warned = gate("build");
        assertEquals(0, warned.code(), warned.out());
        assertTrue(warned.out().contains("on the revocation list of the organization"), warned.out());
    }

    @Test
    void aRevocationListThatIsAFileCountsAndOneThatCannotBeReadMakesTheGateIncomplete() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\nrevoked-keys-file = \"revoked.txt\"\n", false);
        Files.writeString(project.resolve("revoked.txt"), "# withdrawn\n" + JSPECIFY + " compromised\n");
        final var listed = gate("build");
        assertEquals(1, listed.code(), listed.out());
        assertTrue(listed.out().contains("on the revocation list of the organization"), listed.out());
        Files.writeString(project.resolve("revoked.txt"), "not a key\n");
        final var broken = gate("build");
        assertEquals(1, broken.code(), broken.out());
        assertTrue(broken.out().contains("INCOMPLETE") && broken.out().contains("line 1") && broken.out().contains("a withdrawn key could still count"), broken.out());
        Files.delete(project.resolve("revoked.txt"));
        assertTrue(gate("build").out().contains("cannot be read"));
    }

    @Test
    void aRevocationListFromAnAddressThatWasNotFetchedMakesTheGateIncompleteNeverAPass() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\nrevoked-keys-url = \"https://lists.example.org/revoked.txt\"\nrevoked-keys-signer = \"" + JSPECIFY + "\"\n", false);
        final var result = gate("build");
        assertEquals(1, result.code(), result.out());
        assertTrue(result.out().contains("INCOMPLETE") && result.out().contains("has not been fetched; run: nabu security deps keys revocations")
                && result.out().contains("a withdrawn key could still count"), result.out());
    }

    @Test
    void keyDataThatIsTooOldMakesTheGateIncompleteUntilTheKeysAreRefreshed() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", false);
        Files.setLastModifiedTime(home.resolve("keys/" + JSPECIFY + ".asc"), java.nio.file.attribute.FileTime.from(NOW.minus(java.time.Duration.ofDays(45))));
        final var stale = gate("build");
        assertEquals(1, stale.code(), stale.out());
        assertTrue(stale.out().contains("INCOMPLETE: signatures cannot be checked, KEY_STALE: pkg:maven/org.jspecify/jspecify@1.0.0"), stale.out());
        assertTrue(stale.out().contains("deps keys refresh " + JSPECIFY), stale.out());
        // a longer limit in the policy, or a refresh, and it passes
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")) + "key-max-age-days = 60\n");
        assertEquals(0, gate("build").code());
    }

    @Test
    void warnTurnsABadSignatureIntoAWarningThatDoesNotBlock() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"warn\"\n", true);
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
        assertTrue(result.out().contains("build gate: WARN"), result.out());
        assertTrue(result.out().contains("warning: BAD: pkg:maven/org.hamcrest/hamcrest@3.0"), result.out());
    }

    @Test
    void failMakesABadSignatureAFailure() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", true);
        final var result = gate("build");
        assertEquals(1, result.code());
        assertTrue(result.out().contains("build gate: FAIL"), result.out());
        assertTrue(result.out().contains("FAIL: signature of pkg:maven/org.hamcrest/hamcrest@3.0 does not hold: KEY_NOT_VALID_AT_SIGNING"), result.out());
    }

    @Test
    void failMakesWhatCannotBeCheckedIncompleteAndNeverAPass() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", false);
        // no pin, no key, no signature, no look
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("pin org.jspecify " + JSPECIFY + "\n", "")
                + "artifact com.example:plain:1 compile " + put("com/example/plain/1", "plain-1.jar", "jspecify-1.0.0.jar", null) + "\n"
                + "artifact org.nokey:y:1 compile " + put("org/nokey/y/1", "y-1.jar", "jspecify-1.0.0.jar", "jspecify-1.0.0.jar.asc") + "\n"
                + "artifact org.unknown:z:1 compile " + "2".repeat(64) + "\n");
        final var result = gate("build");
        assertEquals(1, result.code(), "a gate that is mandatory stops on INCOMPLETE");
        assertTrue(result.out().contains("build gate: INCOMPLETE"), result.out());
        assertTrue(result.out().contains("INCOMPLETE: signatures cannot be checked, NOT_PINNED: 2 artifacts of 2 groups (pkg:maven/org.jspecify/jspecify@1.0.0, pkg:maven/org.nokey/y@1)"), result.out());
        assertTrue(result.out().contains("UNSIGNED: pkg:maven/com.example/plain@1"), result.out());
        assertTrue(result.out().contains("UNKNOWN: pkg:maven/org.unknown/z@1"), result.out());
        assertTrue(result.out().contains("NOT_PINNED"), result.out());
    }

    @Test
    void aSignatureExceptionThatCountsLetsItPassAndSaysSo() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n[[security.dependencies.signature-exceptions]]\nartifact = \"org.hamcrest\"\nreason = \"key expired\"\n"
                + "owner = \"team\"\nexpires = 2027-02-01\n", true);
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
        assertTrue(result.out().contains("signature of pkg:maven/org.hamcrest/hamcrest@3.0 excepted (BAD)"), result.out());
        assertTrue(result.out().contains("1 of 2 verified, 1 excepted"), result.out());
    }

    @Test
    void anExceptionThatEndedOrIsTooLongDoesNotCount() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n[[security.dependencies.signature-exceptions]]\nartifact = \"org.hamcrest\"\nreason = \"r\"\n"
                + "owner = \"team\"\nexpires = 2026-12-23\n", true);
        final var ended = gate("build");
        assertEquals(1, ended.code());
        assertTrue(ended.out().contains("the exception of team ended on 2026-12-23"), ended.out());

        deleteProject();
        project("[security.dependencies]\nrequire-signature = \"fail\"\n[[security.dependencies.signature-exceptions]]\nartifact = \"org.hamcrest\"\nreason = \"r\"\n"
                + "owner = \"team\"\nexpires = 2030-01-01\n", true);
        final var tooLong = gate("build");
        assertEquals(1, tooLong.code());
        assertTrue(tooLong.out().contains("warning: the signature exception for org.hamcrest ends on 2030-01-01, more than exception-policy.max-days (90)"), tooLong.out());
    }

    @Test
    void theGateNeverAsksTheNetworkAndAFileThatIsNotTheLockedOneIsBad() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", false);
        // another file than the one that nabu.lock names, with a valid signature of its own
        Files.write(home.resolve("repository/org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar"), resource("hamcrest-3.0.jar"));
        final var result = gate("build");
        assertEquals(1, result.code());
        assertTrue(result.out().contains("is not the file of nabu.lock"), result.out());
    }

    @Test
    void theStatesAreInTheSbomOfTheReleaseGateAndInTheReport() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"warn\"\n", true);
        final var result = gate("release");
        assertTrue(result.out().contains("pkg:maven") || result.out().contains("release gate"), result.out());
        final var sbom = Files.readString(project.resolve("target/nabu/security/com.example.core.cdx.json"));
        assertTrue(sbom.contains("\"nabu:signature\""), sbom);
        assertTrue(sbom.contains("\"VERIFIED\"") && sbom.contains("\"BAD\""), sbom);
        assertTrue(sbom.contains("\"nabu:signing-key\"") && sbom.contains(JSPECIFY), sbom);
        assertFalse(sbom.contains("\"nabu:signing-key\",\"value\":\"" + HAMCREST), "only a verified signature names its key");
        assertTrue(Files.readString(project.resolve("target/nabu/security/last-gate.json")).contains("\"dependency-signatures\""), "in the report");
        final var out = new ByteArrayOutputStream();
        GateCommand.run("status", List.of("--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream()), home, Map.of(), NOW, "0.1.0");
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("dependency-signatures: 1 VERIFIED, 1 BAD (of 2)"), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void withoutTheSettingTheSbomIsAsItWas() throws Exception {
        project("", true);
        gate("release");
        assertFalse(Files.readString(project.resolve("target/nabu/security/com.example.core.cdx.json")).contains("nabu:signature"));
        assertFalse(Files.readString(project.resolve("target/nabu/security/last-gate.json")).contains("dependency-signatures"));
    }

    @Test
    void theTestLauncherThatThisBuildDidNotFetchDoesNotMakeTheGateIncomplete() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", false);
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock"))
                + "\nmodule com.example.core:junit-console\ndeclared " + "d".repeat(64) + "\nartifact org.junit.platform:junit-platform-console:6.0.3 compile " + "1".repeat(64) + "\n");
        final var result = gate("build");
        assertEquals(0, result.code(), result.out());
        assertTrue(result.out().contains("1 of 2 verified"), result.out());
        assertTrue(result.out().contains("1 only for running tests and not fetched by this build"), result.out());
    }

    @Test
    void manyArtifactsAreOneLinePerStateAndNotOnePerGroup() throws Exception {
        project("[security.dependencies]\nrequire-signature = \"fail\"\n", false);
        final var lock = new StringBuilder(Files.readString(project.resolve("nabu.lock")));
        for (int i = 1; i <= 6; i++) {
            lock.append("artifact com.example").append(i).append(":lib:1 compile ").append(put("com/example" + i + "/lib/1", "lib-1.jar", "jspecify-1.0.0.jar", null)).append("\n");
        }
        Files.writeString(project.resolve("nabu.lock"), lock.toString());
        final var result = gate("build");
        assertEquals(1, result.code(), result.out());
        final var lines = result.out().lines().filter(l -> l.contains("signatures cannot be checked")).toList();
        assertEquals(1, lines.size(), "six groups, one state, one line: " + result.out());
        assertTrue(lines.get(0).contains("UNSIGNED: 6 artifacts of 6 groups (pkg:maven/com.example1/lib@1, pkg:maven/com.example2/lib@1, pkg:maven/com.example3/lib@1, and 3 more)"), lines.get(0));
        assertTrue(lines.get(0).contains("nabu security signatures --verify"), lines.get(0));
        assertTrue(result.out().contains("1 of 7 verified"), result.out());
    }
}
