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

    private static final String ADVISORY = "{\"id\":\"GHSA-gate-0001\",\"database_specific\":{\"severity\":\"HIGH\"},\"affected\":[{\"package\":"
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
    void theFixedVersionPassesTheGate() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n");
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("32.1.3-jre", "33.0"));
        data();
        final var gate = run("gate", "build", "--project", project.toString());
        assertEquals(0, gate.code(), gate.err());
        assertTrue(gate.out().contains("build gate: PASS"), gate.out());
    }

    @Test
    void theReleaseGateWritesTheSbomAndCannotVerifySignaturesYet() throws Exception {
        final var project = project("[security]\nprofile = \"standard\"\n\n[security.gates.release]\nrequire-signature = true\n");
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("32.1.3-jre", "33.0"));
        data();
        final var gate = run("gate", "release", "--project", project.toString());
        assertEquals(1, gate.code());
        assertTrue(gate.out().contains("release gate: INCOMPLETE (blocks)"), gate.out());
        assertTrue(gate.out().contains("cannot sign or verify signatures yet"), gate.out());
        assertTrue(gate.out().contains("target/nabu/security/com.example.core.cdx.json"), gate.out());
        assertTrue(Files.exists(project.resolve("target/nabu/security/com.example.core.cdx.json")));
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
