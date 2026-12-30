package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.gate.GateCommand;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.osv.OsvStore;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.Assumptions;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The adapter for the JSON of checksec, and the release gate with the real checksec from {@code security-catalog/catalog.toml}. The second runs
 * only on Linux where the release archive of the platform is named by {@code -Dnabu.checksec.archive=<file>}; otherwise it is skipped.
 */
class ChecksecTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    @TempDir
    Path dir;

    /** What checksec writes for the executable {@code app} in the temporary project, which is a path of this platform. */
    private String json(final String pie, final String status) {
        return """
                [{"name":"%s","checks":{"pie":{"value":"%s","status":"%s"},"relro":{"value":"Full RELRO","status":"green"},
                "nx":{"value":"NX enabled","status":"green"},"canary":{"value":"Canary Found","status":"green"},
                "rpath":{"value":"No RPATH","status":"green"},"runpath":{"value":"No RUNPATH","status":"green"}}}]
                """.formatted(dir.resolve("app").toString().replace("\\", "\\\\"), pie, status);
    }

    @Test
    void aPropertyThatIsMissingIsAFindingAndOneThatCannotBeDeterminedIsNoAnswer() {
        final var findings = ChecksecJsonAdapter.parse(json("PIE Disabled", "red"), "checksec", dir);
        assertEquals(List.of("hardening.checked", "hardening.pie"), findings.stream().map(f -> f.ruleId()).toList());
        assertEquals("app", findings.get(1).location().path());
        // what checksec writes, with exit code 0, for a file that it cannot read
        assertThrows(ToolException.class, () -> ChecksecJsonAdapter.parse(json("Error checking PIE", "red"), "checksec", dir));
        assertThrows(ToolException.class, () -> ChecksecJsonAdapter.parse("[{\"name\":\"a\",\"checks\":{}}]", "checksec", dir));
        assertThrows(ToolException.class, () -> ChecksecJsonAdapter.parse("[]", "checksec", dir));
        assertThrows(ToolException.class, () -> ChecksecJsonAdapter.parse("File is not an ELF file: x", "checksec", dir));
    }

    private void install() throws Exception {
        final var name = System.getProperty("nabu.checksec.archive");
        Assumptions.assumeTrue(name != null && Files.isRegularFile(Path.of(name)) && System.getProperty("os.name").equals("Linux"),
                "no checksec archive given (-Dnabu.checksec.archive=<file>), or not Linux");
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml"), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        final Fetcher fetcher = (uri, target, expected) -> {
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.copy(Path.of(name), target);
            return Signatures.sha256(target);
        };
        final var tool = Catalog.load(catalogFile, java.util.Set.of(publicKey)).find("checksec");
        final var installed = new Installer(new ToolStore(dir.resolve("home").resolve("tools")), fetcher, new LocalProcessRuntime(), Installer.currentPlatform())
                .install(tool, null, null, NOW);
        assertTrue(installed.healthChecked(), "checksec started");
    }

    /** The release gate of a project with one module whose "native executable" is a copy of the given file. */
    private String release(final String name, final String required, final Path executable) throws Exception {
        final var project = Files.createDirectories(dir.resolve(name));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n\n[security]\n[security.analysis]\ndependency-scan = false\n"
                + "secrets = false\n[security.gates.release]\nrequire-sbom = false\nrequire-hardening = " + required + "\n");
        Files.createDirectories(project.resolve("app"));
        Files.writeString(project.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule app\ndeclared " + "a".repeat(64) + "\n");
        if (executable != null) {
            Files.copy(executable, Files.createDirectories(project.resolve("app/target/nabu/native")).resolve("app"));
        }
        new OsvStore(dir.resolve("home").resolve("security").resolve("osv"));
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = GateCommand.run("gate", List.of("release", "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return code + "\n" + out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theReleaseGateRequiresWhatThePolicyNamesOfTheNativeExecutable() throws Exception {
        install();
        final var ls = Path.of("/usr/bin/ls");
        final var good = release("good", "[\"pie\", \"nx\"]", ls);
        assertTrue(good.contains("hardening checked for 1 native executable") && !good.contains("require-hardening names"), good);

        // a file that is not an executable: checksec still exits with 0
        final var text = Files.writeString(dir.resolve("text"), "not a program");
        final var unreadable = release("unreadable", "[\"nx\"]", text);
        assertTrue(!unreadable.startsWith("0") && unreadable.contains("could not determine"), unreadable);

        final var none = release("none", "[\"nx\"]", null);
        assertTrue(!none.startsWith("0") && none.contains("no native executable"), none);
    }
}
