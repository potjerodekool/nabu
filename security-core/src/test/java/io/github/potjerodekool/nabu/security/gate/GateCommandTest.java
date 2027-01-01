package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.osv.OsvStore;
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

class GateCommandTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    private static final String ADVISORY = "{\"id\":\"GHSA-gate-0001\",\"aliases\":[\"CVE-2099-0001\"],\"database_specific\":{\"severity\":\"HIGH\"},\"affected\":[{\"package\":"
            + "{\"ecosystem\":\"Maven\",\"name\":\"com.google.guava:guava\"},\"ranges\":[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"0\"},"
            + "{\"fixed\":\"33.0\"}]}]}]}";

    @TempDir
    Path dir;

    private record Result(int code, String out, String err) {
    }

    private Path project(final String security) throws Exception {
        final var project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n" + security);
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core").resolve("module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact com.google.guava:guava:32.1.3-jre compile " + "1".repeat(64) + "\n");
        return project;
    }

    private void data() throws Exception {
        final var record = dir.resolve("r.json");
        Files.writeString(record, ADVISORY);
        new OsvStore(dir.resolve("home").resolve("security").resolve("osv")).importOsv(record, "fixture", "", NOW);
    }

    private Result run(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = GateCommand.run(args[0], List.of(args).subList(1, args.length), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aGateRunAndItsPolicyFileAreInTheAuditLog() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n");
        data();
        run("gate", "build", "--project", project.toString());
        run("gate", "build", "--project", project.toString());
        final var log = new io.github.potjerodekool.nabu.security.audit.AuditLog(dir.resolve("home"));
        final var lines = Files.readAllLines(log.file());
        assertEquals(1, lines.stream().filter(l -> l.contains("\"policy-file\"")).count(), lines.toString());
        assertEquals(2, lines.stream().filter(l -> l.contains("\"gate\"") && l.contains("\"FAIL\"")).count(), lines.toString());
        assertEquals(java.util.List.of(), log.verify().problems());
    }

    private Path sbom(final String release, final String version) throws Exception {
        final var file = Files.createDirectories(dir.resolve("releases").resolve(release)).resolve("app.cdx.json");
        return Files.writeString(file, "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.6\",\"components\":[{\"type\":\"library\",\"group\":\"com.google.guava\","
                + "\"name\":\"guava\",\"version\":\"" + version + "\",\"purl\":\"pkg:maven/com.google.guava/guava@" + version + "\"}]}");
    }

    @Test
    void storedSbomsAreJudgedWithoutAProject() throws Exception {
        data();
        final var old = sbom("1.0", "32.1.3-jre").toString();
        final var fixed = sbom("2.0", "33.0.0-jre").toString();
        final var at = Files.createDirectories(dir.resolve("watch")).toString();

        final var good = run("gate", "build", "--sbom", fixed, "--project", at);
        assertEquals(0, good.code(), good.out() + good.err());

        final var both = run("gate", "build", "--sbom", old, "--sbom", fixed, "--project", at);
        assertEquals(1, both.code(), both.out() + both.err());
        // the two files have the same name, so the finding says which one it is in
        assertTrue(both.out().contains("GHSA-gate-0001"), both.out());
        final var report = Files.readString(dir.resolve("watch").resolve(BuildGate.LAST_RESULT));
        assertTrue(report.contains("1.0/app.cdx.json") && report.contains("2.0/app.cdx.json"), report);

        final var unreadable = Files.writeString(dir.resolve("broken.json"), "not an SBOM").toString();
        final var broken = run("gate", "build", "--sbom", unreadable, "--sbom", fixed, "--project", at);
        assertEquals(1, broken.code(), broken.out());
        assertTrue(broken.out().contains("INCOMPLETE"), broken.out());

        Files.writeString(Path.of(fixed + ".nabu-sig"), "not a signature");
        final var tampered = run("gate", "build", "--sbom", fixed, "--project", at);
        assertEquals(1, tampered.code(), tampered.out());
        assertTrue(tampered.out().contains("does not verify"), tampered.out());

        assertEquals(2, run("gate", "release", "--sbom", fixed).code());
    }

    @Test
    void aProjectWithoutAPolicyIsNotChecked() throws Exception {
        final var result = run("gate", "build", "--project", project("").toString());
        assertEquals(0, result.code());
        assertTrue(result.out().contains("no security policy"), result.out());
    }

    @Test
    void theGateBlocksWithExitCodeOneAndStatusShowsTheLastResult() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n");
        data();
        final var gate = run("gate", "build", "--project", project.toString());
        assertEquals(1, gate.code(), gate.err());
        assertTrue(gate.out().contains("build gate: FAIL (blocks)"), gate.out());
        assertTrue(gate.out().contains("GHSA-gate-0001"), gate.out());

        final var status = run("status", "--project", project.toString());
        assertEquals(0, status.code());
        assertTrue(status.out().contains("last result 2026-12-22T10:00:00Z: FAIL"), status.out());
        assertTrue(status.out().contains("BUILD gate: FAIL"), status.out());
        assertTrue(status.out().contains("findings: 1"), status.out());
        assertTrue(status.out().contains("vulnerability-data.age-days: 0"), status.out());
    }

    @Test
    void anExploitedVulnerabilityBlocksWhateverItsSeverityWhenThePolicySaysSo() throws Exception {
        // the development gate blocks on CRITICAL only; the advisory of the fixture is not
        final var reported = project("[security]\nprofile = \"standard\"\n\n[security.gates.build]\nblock-on = [\"CRITICAL\"]\n");
        data();
        assertTrue(run("gate", "build", "--project", reported.toString()).out().contains("WARN"));

        final var blocked = project("[security]\nprofile = \"standard\"\n\n[security.gates.build]\nblock-on = [\"CRITICAL\"]\nblock-exploited = true\n");
        final var missing = run("gate", "build", "--project", blocked.toString());
        assertTrue(missing.out().contains("INCOMPLETE"), missing.out() + missing.err());
        assertTrue(missing.out().contains("nabu security update --kev"), missing.out());

        final var file = Files.writeString(dir.resolve("kev.json"), "{\"vulnerabilities\":[{\"cveID\":\"CVE-2099-0009\"}]}");
        final var store = new io.github.potjerodekool.nabu.security.osv.KevStore(dir.resolve("home").resolve("security").resolve("osv"));
        store.importCatalog(file, "fixture", NOW);
        final var other = run("gate", "build", "--project", blocked.toString());
        assertEquals(0, other.code(), other.out());
        assertFalse(other.out().contains("actively exploited"), other.out());

        Files.writeString(file, "{\"vulnerabilities\":[{\"cveID\":\"CVE-2099-0001\"}]}");
        store.importCatalog(file, "fixture", NOW);
        final var exploited = run("gate", "build", "--project", blocked.toString());
        assertEquals(1, exploited.code(), exploited.out() + exploited.err());
        assertTrue(exploited.out().contains("build gate: FAIL (blocks)"), exploited.out());
        assertTrue(exploited.out().contains("actively exploited"), exploited.out());

        store.importCatalog(file, "fixture", NOW.minus(java.time.Duration.ofDays(400)));
        assertTrue(run("gate", "build", "--project", blocked.toString()).out().contains("days old"));
    }

    @Test
    void theFixedVersionPassesTheGate() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n");
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("32.1.3-jre", "33.0"));
        data();
        final var gate = run("gate", "build", "--project", project.toString());
        assertEquals(0, gate.code(), gate.err());
        assertTrue(gate.out().contains("build gate: PASS"), gate.out());
    }

    private Path fixedProject(final String security) throws Exception {
        final var project = project(security);
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("32.1.3-jre", "33.0"));
        data();
        return project;
    }

    @Test
    void theUnsignedReleaseGateWritesTheSbomAndTheProvenanceItIsAskedFor() throws Exception {
        final var project = fixedProject("[security]\nprofile = \"standard\"\n\n[security.gates.release]\nrequire-provenance = true\n");
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(0, gate.code(), gate.out() + gate.err());
        assertTrue(gate.out().contains("release gate: PASS"), gate.out());
        assertTrue(gate.out().contains("target/nabu/security/com.example.core.cdx.json"), gate.out());
        assertTrue(gate.out().contains("target/nabu/security/com.example.core.provenance.json"), gate.out());
        assertTrue(Files.exists(project.resolve("target/nabu/security/com.example.core.cdx.json")));
        assertTrue(Files.exists(project.resolve("target/nabu/security/com.example.core.provenance.json")));
    }

    @Test
    void whenSignaturesAreRequiredAMissingSignatureFailsTheReleaseGate() throws Exception {
        final var project = fixedProject("[security]\nprofile = \"standard\"\n\n[security.gates.release]\nrequire-signature = true\n");
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code());
        assertTrue(gate.out().contains("release gate: FAIL (blocks)"), gate.out());
        assertTrue(gate.out().contains("missing") && gate.out().contains("does not exist"), gate.out());
        // a signed file is never made again by the gate: it would not be the one that was signed
        assertFalse(Files.exists(project.resolve("target/nabu/security/com.example.core.cdx.json")));
    }

    @Test
    void aSignedReleaseWithATrustedKeyPassesAndATamperedJarFails() throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        final var project = fixedProject("[security]\nprofile = \"standard\"\n\n[security.gates.release]\nrequire-signature = true\n"
                + "require-provenance = true\n\n[security.signing]\ntrusted-keys = [\"" + publicKey + "\"]\n");
        final var jar = Files.createDirectories(project.resolve("core/target/nabu")).resolve("com.example.core-1.0.0.jar");
        Files.writeString(jar, "jar bytes");
        final var bom = io.github.potjerodekool.nabu.security.sbom.SbomGenerator.generate(project, "com.example.core",
                new io.github.potjerodekool.nabu.security.sbom.SbomGenerator.Options("0.1.0", NOW, true, "Linux"));
        final var sbom = project.resolve("target/nabu/security/com.example.core.cdx.json");
        Files.createDirectories(sbom.getParent());
        Files.writeString(sbom, io.github.potjerodekool.nabu.security.sbom.CycloneDx.write(bom));
        final var provenance = io.github.potjerodekool.nabu.security.supply.Provenance.write(project, "com.example.core", "0.1.0", NOW, Map.of());
        final var key = io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of());
        for (final var file : java.util.List.of(jar, sbom, provenance)) {
            io.github.potjerodekool.nabu.security.supply.Signatures.sign(file, key, NOW);
        }

        final var pass = run("gate", "release", "--project", project.toString());
        assertEquals(0, pass.code(), pass.out());
        assertTrue(pass.out().contains("release gate: PASS"), pass.out());
        assertTrue(pass.out().contains("com.example.core-1.0.0.jar is signed by key"), pass.out());

        Files.writeString(jar, "tampered");
        final var fail = run("gate", "release", "--project", project.toString());
        assertEquals(1, fail.code());
        assertTrue(fail.out().contains("changed") && fail.out().contains("is not the file that was signed"), fail.out());
    }

    /** A project whose jar, SBOM and provenance are made and signed with a trusted key, as a release would have them. */
    private Path signedRelease(final String extraPolicy) throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        final var project = fixedProject("[security]\nprofile = \"standard\"\n\n[security.gates.release]\nrequire-signature = true\nrequire-provenance = true\n"
                + extraPolicy + "\n[security.signing]\ntrusted-keys = [\"" + publicKey + "\"]\n");
        final var jar = Files.createDirectories(project.resolve("core/target/nabu")).resolve("com.example.core-1.0.0.jar");
        Files.writeString(jar, "jar bytes");
        final var bom = io.github.potjerodekool.nabu.security.sbom.SbomGenerator.generate(project, "com.example.core",
                new io.github.potjerodekool.nabu.security.sbom.SbomGenerator.Options("0.1.0", NOW, true, System.getProperty("os.name", "")));
        final var sbom = project.resolve("target/nabu/security/com.example.core.cdx.json");
        Files.createDirectories(sbom.getParent());
        Files.writeString(sbom, io.github.potjerodekool.nabu.security.sbom.CycloneDx.write(bom));
        final var provenance = io.github.potjerodekool.nabu.security.supply.Provenance.write(project, "com.example.core", "0.1.0", NOW, Map.of());
        final var key = io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of());
        for (final var file : java.util.List.of(jar, sbom, provenance)) {
            io.github.potjerodekool.nabu.security.supply.Signatures.sign(file, key, NOW);
        }
        return project;
    }

    @Test
    void aSignedSbomAndProvenanceThatNoLongerMatchTheLockFailTheReleaseGate() throws Exception {
        final var project = signedRelease("");
        assertEquals(0, run("gate", "release", "--project", project.toString()).code());

        // a dependency is added to the lock after the files were made and signed: the signatures are still valid, the files are not current
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")) + "artifact org.slf4j:slf4j-api:2.0.9 compile " + "2".repeat(64) + "\n");
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code(), gate.out());
        assertTrue(gate.out().contains("the signed SBOM is not current for nabu.lock (1 components of the lock are not in it, 0 in it are not in the lock)"), gate.out());
        assertTrue(gate.out().contains("the signed provenance is not current: nabu.lock is not the one it was made from"), gate.out());
    }

    @Test
    void aSignedProvenanceOfAnotherJarFailsTheReleaseGate() throws Exception {
        final var project = signedRelease("");
        final var jar = project.resolve("core/target/nabu/com.example.core-1.0.0.jar");
        // the jar is replaced by another one and signed again; the provenance, which is signed too, still describes the first
        final var keys = dir.resolve("keys");
        Files.writeString(jar, "another jar");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(jar,
                io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of()), NOW);
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code(), gate.out());
        assertTrue(gate.out().contains("the signed provenance is not current: it is for another jar than the one that is there now"), gate.out());
    }

    @Test
    void whenReproducibleIsRequiredTheReleaseGateNeedsAResultForThisJar() throws Exception {
        final var project = signedRelease("require-reproducible = true\n");
        final var none = run("gate", "release", "--project", project.toString());
        assertEquals(1, none.code());
        assertTrue(none.out().contains("not checked: nabu reproduce has not been run for com.example.core"), none.out());

        final var jar = project.resolve("core/target/nabu/com.example.core-1.0.0.jar");
        io.github.potjerodekool.nabu.security.supply.Reproducibility.write(project, "com.example.core", jar, false, List.of("a.class: content differs"), "java 21", NOW);
        final var bad = run("gate", "release", "--project", project.toString());
        assertEquals(1, bad.code());
        assertTrue(bad.out().contains("NOT reproducible") && bad.out().contains("a.class: content differs"), bad.out());

        io.github.potjerodekool.nabu.security.supply.Reproducibility.write(project, "com.example.core", jar, true, List.of(), "java 21", NOW);
        final var good = run("gate", "release", "--project", project.toString());
        assertEquals(0, good.code(), good.out());
        assertTrue(good.out().contains("com.example.core: reproducible: two clean builds gave the same bytes"), good.out());

        // the jar changes (and is signed again): the result is for the old jar
        Files.writeString(jar, "a changed jar");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(jar,
                io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(dir.resolve("keys").resolve("k.key").toString(), project, Map.of()), NOW);
        final var stale = run("gate", "release", "--project", project.toString());
        assertEquals(1, stale.code());
        assertTrue(stale.out().contains("the result of nabu reproduce is for another jar"), stale.out());
    }

    @Test
    void whenAReproducibleNativeExecutableIsRequiredTheReleaseGateNeedsAResultForThisExecutable() throws Exception {
        final var project = signedRelease("require-reproducible-native = true\n");
        final var none = run("gate", "release", "--project", project.toString());
        assertEquals(1, none.code(), none.out());
        assertTrue(none.out().contains("there is no native executable to check"), none.out());

        final var executable = Files.createDirectories(project.resolve("core/target/nabu/native")).resolve("com.example.core");
        Files.writeString(executable, "executable bytes");
        final var unchecked = run("gate", "release", "--project", project.toString());
        assertEquals(1, unchecked.code(), unchecked.out());
        assertTrue(unchecked.out().contains("nabu reproduce --native has not been run for com.example.core"), unchecked.out());

        io.github.potjerodekool.nabu.security.supply.Reproducibility.writeNative(project, "com.example.core", executable, false, List.of("the bytes differ"), "java 21", NOW);
        final var bad = run("gate", "release", "--project", project.toString());
        assertEquals(1, bad.code(), bad.out());
        assertTrue(bad.out().contains("NOT reproducible") && bad.out().contains("the bytes differ"), bad.out());

        io.github.potjerodekool.nabu.security.supply.Reproducibility.writeNative(project, "com.example.core", executable, true, List.of(), "java 21", NOW);
        final var good = run("gate", "release", "--project", project.toString());
        assertEquals(0, good.code(), good.out());

        Files.writeString(executable, "a changed executable");
        final var stale = run("gate", "release", "--project", project.toString());
        assertEquals(1, stale.code(), stale.out());
        assertTrue(stale.out().contains("is for another executable"), stale.out());
    }

    @Test
    void aSignatureOfAKeyThatIsNotTrustedFailsTheReleaseGate() throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        final var other = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("o.key"), keys.resolve("o.pub"), dir.resolve("project"));
        final var project = fixedProject("[security]\n\n[security.gates.release]\nrequire-signature = true\nrequire-sbom = false\n\n"
                + "[security.signing]\ntrusted-keys = [\"" + other + "\"]\n");
        final var jar = Files.createDirectories(project.resolve("core/target/nabu")).resolve("com.example.core-1.0.0.jar");
        Files.writeString(jar, "jar bytes");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(jar,
                io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of()), NOW);
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code());
        assertTrue(gate.out().contains("untrusted") && gate.out().contains("which is not trusted"), gate.out());
    }

    @Test
    void aSignatureOfARevokedKeyFailsTheReleaseGateEvenWhenTheKeyIsTrusted() throws Exception {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var own = io.github.potjerodekool.nabu.security.supply.KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        final var project = fixedProject("[security]\n\n[security.gates.release]\nrequire-signature = true\nrequire-sbom = false\n\n"
                + "[security.signing]\ntrusted-keys = [\"" + own + "\"]\nrevoked-keys = [\"" + io.github.potjerodekool.nabu.security.supply.KeyFiles.keyId(own) + "\"]\n");
        final var jar = Files.createDirectories(project.resolve("core/target/nabu")).resolve("com.example.core-1.0.0.jar");
        Files.writeString(jar, "jar bytes");
        io.github.potjerodekool.nabu.security.supply.Signatures.sign(jar,
                io.github.potjerodekool.nabu.security.supply.KeyFiles.loadPrivate(keys.resolve("k.key").toString(), project, Map.of()), NOW);
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code());
        assertTrue(gate.out().contains("revoked") && gate.out().contains("has been revoked"), gate.out());
    }

    @Test
    void onlyAllowedRepositoriesPassTheBuildGate() throws Exception {
        final var project = fixedProject("[repositories]\ncentral = \"https://repo.example.org/maven2\"\n\n[security]\nprofile = \"standard\"\n\n"
                + "[security.dependencies]\nallowed-repositories = [\"https://repo.maven.apache.org/\"]\n");
        final var gate = run("gate", "build", "--project", project.toString());
        assertEquals(1, gate.code());
        assertTrue(gate.out().contains("the repository central (https://repo.example.org/maven2) is not allowed by dependencies.allowed-repositories"), gate.out());

        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")).replace("https://repo.maven.apache.org/", "https://repo.example.org/"));
        assertEquals(0, run("gate", "build", "--project", project.toString()).code());
    }

    @Test
    void withoutAnyResultStatusSaysSo() throws Exception {
        final var result = run("status", "--project", project("").toString());
        assertEquals(0, result.code());
        assertTrue(result.out().contains("no gate has run"), result.out());
    }

    @Test
    void theCommandLineIsChecked() throws Exception {
        assertEquals(2, run("gate").code());
        assertEquals(2, run("gate", "deployment").code());
        assertEquals(2, run("gate", "build", "--bogus").code());
        assertEquals(2, run("status", "--bogus").code());
        assertFalse(run("gate").err().isEmpty());
    }

    @Test
    void aDirectoryWithoutAProjectIsAnErrorAndNotAPass() {
        final var result = run("gate", "build", "--project", dir.resolve("nowhere").toString());
        assertEquals(1, result.code());
        assertTrue(result.err().contains("does not exist"), result.err());
    }
}
