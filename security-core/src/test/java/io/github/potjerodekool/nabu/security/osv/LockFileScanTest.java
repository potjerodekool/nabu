package io.github.potjerodekool.nabu.security.osv;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockFileScanTest {

    @TempDir
    Path dir;

    private record Out(int code, String out, String err) {
    }

    private Out run(final String command, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = VulnerabilityCommand.run(command, List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), null,
                Instant.parse("2026-12-31T10:00:00Z"), "0.1.0");
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static String record(final String id, final String ecosystem, final String name, final String introduced, final String fixed) {
        return "{\"id\":\"" + id + "\",\"affected\":[{\"package\":{\"ecosystem\":\"" + ecosystem + "\",\"name\":\"" + name
                + "\"},\"ranges\":[{\"type\":\"SEMVER\",\"events\":[{\"introduced\":\"" + introduced + "\"},{\"fixed\":\"" + fixed + "\"}]}]}]}";
    }

    private void load(final String ecosystem, final String... records) throws IOException {
        final var folder = Files.createDirectories(dir.resolve("records-" + ecosystem));
        for (int i = 0; i < records.length; i++) {
            Files.writeString(folder.resolve(i + ".json"), records[i]);
        }
        final var result = run("update", "--ecosystem", ecosystem, "--from", folder.toString());
        assertEquals(0, result.code(), result.err());
    }

    @BeforeEach
    void data() throws IOException {
        load("npm", record("N-1", "npm", "@scope/pkg", "0", "2.0.0"), record("N-2", "npm", "pre", "0", "1.0.0"),
                record("MAL-1", "npm", "evil", "0", "9.9.9"), record("N-3", "npm", "alias-target", "1.0.0", "1.5.0"));
        load("crates.io", record("R-1", "crates.io", "smallvec", "1.0.0", "1.6.1"));
    }

    @Test
    void aPackageLockIsMatchedWithTheOrderOfSemVer() throws IOException {
        final var lock = Files.writeString(dir.resolve("package-lock.json"), """
                {"lockfileVersion": 3, "packages": {
                  "": {"name": "app", "version": "1.0.0"},
                  "node_modules/@scope/pkg": {"version": "1.9.0", "resolved": "https://registry.npmjs.org/x.tgz"},
                  "node_modules/a/node_modules/pre": {"version": "1.0.0-next.1", "dev": true},
                  "node_modules/evil": {"version": "1.0.0"},
                  "node_modules/renamed": {"name": "alias-target", "version": "1.5.0"},
                  "node_modules/linked": {"link": true, "resolved": "packages/linked"}
                }}
                """);
        final var result = run("scan", "--lock", lock.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("N-1 in @scope/pkg 1.9.0"), result.out());
        assertTrue(result.out().contains("N-2 in pre 1.0.0-next.1"), "a pre-release comes before its release: " + result.out());
        assertTrue(result.out().contains("MAL-1 in evil 1.0.0") && result.out().contains("CRITICAL"), result.out());
        assertTrue(!result.out().contains("N-3 in"), "1.5.0 is the fixed version: " + result.out());
        assertTrue(result.err().contains("3 findings, complete"), result.err());
    }

    @Test
    void theOldFormOfAPackageLockAndWhatIsNotFromARegistry() throws IOException {
        final var lock = Files.writeString(dir.resolve("package-lock.json"), """
                {"lockfileVersion": 1, "dependencies": {
                  "a": {"version": "1.0.0", "dependencies": {"@scope/pkg": {"version": "1.0.0"}}},
                  "fromgit": {"version": "git+ssh://git@example.com/x.git#abc"}
                }}
                """);
        final var result = run("scan", "--lock", lock.toString());
        assertTrue(result.out().contains("N-1 in @scope/pkg 1.0.0"), result.out());
        assertTrue(result.err().contains("INCOMPLETE") && result.err().contains("fromgit"), result.err());
    }

    @Test
    void aCargoLockIsMatched() throws IOException {
        final var lock = Files.writeString(dir.resolve("Cargo.lock"), """
                version = 3

                [[package]]
                name = "app"
                version = "0.1.0"

                [[package]]
                name = "smallvec"
                version = "1.6.0"
                source = "registry+https://github.com/rust-lang/crates.io-index"
                """);
        final var result = run("scan", "--lock", lock.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("R-1 in smallvec 1.6.0") && result.out().contains("1.6.1"), result.out());
        assertTrue(result.err().contains("1 findings, complete"), result.err());
    }

    @Test
    void withoutTheDataOfTheEcosystemTheScanIsNotComplete() throws IOException {
        final var lock = Files.writeString(dir.resolve("Cargo.lock"), """
                [[package]]
                name = "smallvec"
                version = "1.6.0"
                source = "registry+https://github.com/rust-lang/crates.io-index"
                """);
        final var empty = Files.createDirectories(dir.resolve("empty"));
        final var result = run("scan", "--lock", lock.toString(), "--data", empty.toString());
        assertTrue(result.err().contains("INCOMPLETE"), result.err());
    }

    @Test
    void anSbomOfAnotherToolWithNpmAndCargoComponents() throws IOException {
        final var sbom = Files.writeString(dir.resolve("bom.json"), """
                {"bomFormat": "CycloneDX", "specVersion": "1.5", "components": [
                  {"type": "library", "name": "pkg", "purl": "pkg:npm/%40scope/pkg@1.0.0"},
                  {"type": "library", "name": "smallvec", "purl": "pkg:cargo/smallvec@1.6.0"}
                ]}
                """);
        final var result = run("scan", "--sbom", sbom.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("N-1 in @scope/pkg 1.0.0") && result.out().contains("R-1 in smallvec 1.6.0"), result.out());
        assertTrue(result.err().contains("2 findings, complete"), result.err());
    }

    @Test
    void theOrderOfSemVer() {
        final var ascending = List.of("0", "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-alpha.beta", "1.0.0-beta.2", "1.0.0-beta.11", "1.0.0-rc.1",
                "1.0.0", "1.9.0", "1.10.0");
        for (int i = 1; i < ascending.size(); i++) {
            assertTrue(SemVer.compare(ascending.get(i - 1), ascending.get(i)) < 0, ascending.get(i - 1) + " < " + ascending.get(i));
        }
        assertEquals(0, SemVer.compare("1.0.0+build.1", "1.0.0"));
    }
}
