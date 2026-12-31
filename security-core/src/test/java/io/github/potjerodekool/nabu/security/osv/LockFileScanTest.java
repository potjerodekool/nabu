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
        load("pypi", record("P-1", "PyPI", "Py_Yaml", "0", "5.4"), record("P-2", "PyPI", "rc", "0", "2.0"));
        load("go", record("G-1", "Go", "github.com/Acme/lib", "0", "1.2.3"));
        load("maven", record("M-1", "Maven", "com.acme:lib", "0", "2.0"));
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

    private Out scan(final String name, final String content) throws IOException {
        final var result = run("scan", "--lock", Files.writeString(dir.resolve(name), content).toString());
        assertEquals(0, result.code(), result.err());
        return result;
    }

    @Test
    void theLockFilesOfGradle() throws IOException {
        final var result = scan("gradle.lockfile", "# comment\ncom.acme:lib:1.0=compileClasspath\nempty=annotationProcessor\n");
        assertTrue(result.out().contains("M-1 in com.acme:lib 1.0"), result.out());
        assertTrue(result.err().contains("1 findings, complete"), result.err());
    }

    @Test
    void aPomIsNeverCompleteAndTakesVersionsFromItsProperties() throws IOException {
        final var result = scan("pom.xml", """
                <project><version>1</version><properties><v>1.5</v></properties>
                  <dependencyManagement><dependencies><dependency><groupId>com.acme</groupId><artifactId>lib</artifactId><version>${v}</version></dependency></dependencies></dependencyManagement>
                  <dependencies>
                    <dependency><groupId>com.acme</groupId><artifactId>lib</artifactId></dependency>
                    <dependency><groupId>com.acme</groupId><artifactId>fromparent</artifactId></dependency>
                  </dependencies>
                </project>
                """);
        assertTrue(result.out().contains("M-1 in com.acme:lib 1.5"), result.out());
        assertTrue(result.err().contains("INCOMPLETE") && result.err().contains("fromparent") && result.err().contains("declared"), result.err());
        final var entity = run("scan", "--lock", Files.writeString(dir.resolve("pom.xml"),
                "<!DOCTYPE project [<!ENTITY x SYSTEM \"file:///etc/hostname\">]><project>&x;</project>").toString());
        assertEquals(1, entity.code(), "a DTD is refused: " + entity.out());
    }

    @Test
    void aGoModWithAReplacement() throws IOException {
        final var result = scan("go.mod", """
                module example.com/app
                go 1.22
                require (
                \tgithub.com/Acme/lib v1.0.0 // indirect
                \texample.com/local v1.0.0
                )
                replace example.com/local => ../local
                """);
        assertTrue(result.out().contains("G-1 in github.com/Acme/lib 1.0.0"), result.out());
        assertTrue(result.err().contains("INCOMPLETE") && result.err().contains("example.com/local"), result.err());
    }

    @Test
    void thePythonFiles() throws IOException {
        final var poetry = scan("poetry.lock", "[[package]]\nname = \"py.yaml\"\nversion = \"5.3.1\"\n");
        assertTrue(poetry.out().contains("P-1 in py-yaml 5.3.1") && poetry.err().contains("1 findings, complete"), poetry.out() + poetry.err());
        final var uv = scan("uv.lock", """
                [[package]]
                name = "app"
                version = "1"
                source = { virtual = "." }

                [[package]]
                name = "rc"
                version = "2.0rc1"
                source = { registry = "https://pypi.org/simple" }
                """);
        assertTrue(uv.out().contains("P-2 in rc 2.0rc1") && uv.err().contains("1 findings, complete"), uv.out() + uv.err());
        final var hashed = scan("requirements.txt", "PY_YAML==5.3.1 \\\n    --hash=sha256:00\n");
        assertTrue(hashed.out().contains("P-1 in py-yaml 5.3.1") && hashed.err().contains("1 findings, complete"), hashed.out() + hashed.err());
        final var loose = scan("requirements-dev.txt", "-r other.txt\npy-yaml==5.4 ; python_version > '3'\nflask>=2\n");
        assertTrue(loose.err().contains("0 findings, INCOMPLETE") && loose.err().contains("other.txt") && loose.err().contains("flask"), loose.err());
    }

    private Out gate(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var all = new java.util.ArrayList<>(List.of("build", "--project", dir.resolve("app").toString(), "--data",
                dir.resolve("home").resolve("security").resolve("osv").toString()));
        all.addAll(List.of(args));
        final int code = io.github.potjerodekool.nabu.security.gate.GateCommand.run("gate", all, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), Instant.parse("2026-12-31T10:00:00Z"), "0.1.0");
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theBuildGateOverLockFiles() throws IOException {
        Files.createDirectories(dir.resolve("app"));
        final var cargo = Files.writeString(dir.resolve("Cargo.lock"), "[[package]]\nname = \"smallvec\"\nversion = \"1.6.0\"\n"
                + "source = \"registry+https://github.com/rust-lang/crates.io-index\"\n").toString();
        final var npm = Files.writeString(dir.resolve("package-lock.json"),
                "{\"lockfileVersion\": 3, \"packages\": {\"node_modules/evil\": {\"version\": \"1.0.0\"}}}").toString();
        // no policy: the defaults apply, and a critical finding blocks
        final var blocked = gate("--lock", cargo, "--lock", npm);
        assertEquals(1, blocked.code(), blocked.out() + blocked.err());
        assertTrue(blocked.out().contains("MAL-1") && blocked.out().contains("there is no security policy"), blocked.out());
        final var report = Files.readString(dir.resolve("app").resolve("target/nabu/security/last-gate.json"));
        assertTrue(report.contains("package-lock.json:") && report.contains("Cargo.lock:"), report);

        // a finding of medium severity passes, an incomplete file does not
        assertEquals(0, gate("--lock", cargo).code(), gate("--lock", cargo).out());
        final var pom = Files.writeString(dir.resolve("pom.xml"), "<project><dependencies/></project>").toString();
        final var incomplete = gate("--lock", pom);
        assertEquals(1, incomplete.code(), incomplete.out());
        assertTrue(incomplete.out().contains("INCOMPLETE"), incomplete.out());
        assertTrue(Files.readString(dir.resolve("home/security/audit.jsonl")).contains("\"gate\""));
    }

    @Test
    void anExtraSourceIsMatchedBesideOsvAndCanBeTakenOut() throws IOException {
        final var own = Files.writeString(dir.resolve("own.json"), record("ACME-1", "crates.io", "smallvec", "0", "1.7.0"));
        assertEquals(0, run("update", "--ecosystem", "crates.io", "--source", "acme", "--from", own.toString()).code());
        final var lock = Files.writeString(dir.resolve("Cargo.lock"), "[[package]]\nname = \"smallvec\"\nversion = \"1.6.0\"\n"
                + "source = \"registry+https://github.com/rust-lang/crates.io-index\"\n").toString();
        final var both = run("scan", "--lock", lock);
        assertTrue(both.out().contains("R-1 in") && both.out().contains("ACME-1 in"), both.out());
        assertTrue(both.out().contains("vulnerability-data.osv-crates.io+acme"), both.out());

        // the data of OSV is replaced without touching the extra source
        load("crates.io", record("R-2", "crates.io", "smallvec", "0", "1.6.1"));
        final var after = run("scan", "--lock", lock);
        assertTrue(after.out().contains("R-2 in") && after.out().contains("ACME-1 in") && !after.out().contains("R-1 in"), after.out());

        assertEquals(0, run("update", "--ecosystem", "crates.io", "--remove-source", "acme").code());
        assertTrue(!run("scan", "--lock", lock).out().contains("ACME-1"));
        assertEquals(1, run("update", "--ecosystem", "crates.io", "--remove-source", "acme").code());
        assertEquals(1, run("update", "--source", "../x", "--from", own.toString()).code());
        assertEquals(2, run("update", "--source", "acme").code());

        // an address that does not say what it is: the content does
        final Fetcher fetcher = (uri, target, sha) -> {
            Files.createDirectories(target.getParent());
            Files.writeString(target, record("ACME-2", "crates.io", "smallvec", "0", "1.7.0"));
            return "00";
        };
        final var out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        assertEquals(0, VulnerabilityCommand.run("update", List.of("--ecosystem", "crates.io", "--source", "web", "--url", "https://example.com/advisories"),
                out, out, dir.resolve("home"), Map.of(), fetcher, Instant.parse("2026-12-31T10:00:00Z"), "0.1.0"));
        assertTrue(run("scan", "--lock", lock).out().contains("ACME-2 in"));
        // nothing for this ecosystem is refused, and what was there stays
        final var other = run("update", "--ecosystem", "crates.io", "--source", "web", "--from",
                Files.writeString(dir.resolve("other.json"), record("X-1", "npm", "x", "0", "1.0.0")).toString());
        assertEquals(1, other.code(), other.out() + other.err());
        assertTrue(run("scan", "--lock", lock).out().contains("ACME-2 in"));
    }

    @Test
    void theOrderOfPython() {
        final var ascending = List.of("0", "1.0.dev1", "1.0a1", "1.0b2.post1.dev1", "1.0b2.post1", "1.0rc1", "1.0", "1.0+local", "1.0.post1", "1.1.dev1", "1!0.1");
        for (int i = 1; i < ascending.size(); i++) {
            assertTrue(Pep440.compare(ascending.get(i - 1), ascending.get(i)) < 0, ascending.get(i - 1) + " < " + ascending.get(i));
        }
        assertEquals(0, Pep440.compare("1.0", "1.0.0"));
        assertEquals(0, Pep440.compare("1.0alpha1", "1.0.a.1"));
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
