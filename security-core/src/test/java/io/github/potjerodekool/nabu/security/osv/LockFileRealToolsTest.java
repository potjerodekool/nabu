package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.sbom.SbomReader;
import io.github.potjerodekool.nabu.security.sbom.Vex;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.nabu.security.tools.Catalog;
import io.github.potjerodekool.nabu.security.tools.Installer;
import io.github.potjerodekool.nabu.security.tools.LocalProcessRuntime;
import io.github.potjerodekool.nabu.security.tools.ToolStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lock files as the real tools write them: npm, Cargo, Go, Poetry, uv, pip-compile and Gradle, and the SBOM of Syft (installed from
 * {@code security-catalog/catalog.toml}). The tools must be on the machine (Syft excepted) and download packages from their registries, so
 * this runs only with {@code -Dnabu.lockfiles.real=true} ({@code .github/workflows/lock-files.yml}). The advisories are made up for the test,
 * about versions that are asked for, so that the outcome does not depend on the day.
 */
class LockFileRealToolsTest {

    private static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");

    /** Not cleaned up: Gradle and Go leave files that are in use or read only. */
    @TempDir(cleanup = CleanupMode.NEVER)
    Path dir;

    @BeforeEach
    void data() throws IOException {
        Assumptions.assumeTrue(Boolean.getBoolean("nabu.lockfiles.real"), "the real tools are run only with -Dnabu.lockfiles.real=true");
        load("npm", "npm", "lodash", "4.17.21");
        load("crates.io", "crates.io", "smallvec", "1.6.1");
        load("go", "Go", "golang.org/x/text", "0.3.8");
        load("pypi", "PyPI", "jinja2", "2.11.3");
        load("maven", "Maven", "commons-io:commons-io", "2.7");
    }

    private void load(final String option, final String ecosystem, final String name, final String fixed) throws IOException {
        final var record = Files.writeString(dir.resolve(option.replace('.', '-') + "-record.json"), "{\"id\":\"TEST-" + option
                + "\",\"affected\":[{\"package\":{\"ecosystem\":\"" + ecosystem + "\",\"name\":\"" + name
                + "\"},\"ranges\":[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"0\"},{\"fixed\":\"" + fixed + "\"}]}]}]}");
        final var result = nabu("update", "--ecosystem", option, "--from", record.toString());
        assertEquals(0, result.code(), result.err());
    }

    private record Out(int code, String out, String err) {
    }

    private Out nabu(final String command, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = VulnerabilityCommand.run(command, List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("nabu"), Map.of(), null, NOW, "0.1.0");
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path project(final String name) throws IOException {
        return Files.createDirectories(dir.resolve(name));
    }

    private static void tool(final Path directory, final String... arguments) throws Exception {
        final var command = new ArrayList<>(List.of(arguments));
        // npm and Gradle are .cmd and .bat files on Windows, which only a command shell starts
        if (System.getProperty("os.name", "").startsWith("Windows")) {
            command.addAll(0, List.of("cmd", "/c"));
        }
        final var log = Files.createTempFile("tool", ".log");
        final var process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        process.getOutputStream().close();
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError(String.join(" ", command) + " did not end:\n" + Files.readString(log));
        }
        assertEquals(0, process.exitValue(), String.join(" ", command) + ":\n" + Files.readString(log));
    }

    /** The file is read, the made-up advisory is found and nothing is left unchecked. */
    private void found(final Path lock, final String id) {
        final var result = nabu("scan", "--lock", lock.toString());
        System.out.println("LockFileRealToolsTest: " + lock.getFileName() + ": " + result.err().strip());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains(id), result.out() + result.err());
        assertTrue(result.err().contains("1 findings, complete"), result.err());
    }

    private static Path packageLock(final Path project) throws Exception {
        Files.writeString(project.resolve("package.json"), "{\"name\":\"demo\",\"version\":\"1.0.0\",\"dependencies\":{\"lodash\":\"4.17.15\"}}");
        tool(project, "npm", "install", "--package-lock-only", "--ignore-scripts", "--no-audit", "--no-fund");
        return project.resolve("package-lock.json");
    }

    @Test
    void npm() throws Exception {
        found(packageLock(project("npm")), "TEST-npm");
    }

    @Test
    void cargo() throws Exception {
        final var project = project("cargo");
        Files.writeString(project.resolve("Cargo.toml"), "[package]\nname=\"demo\"\nversion=\"0.1.0\"\nedition=\"2021\"\n[dependencies]\nsmallvec=\"=1.6.0\"\n");
        Files.writeString(Files.createDirectories(project.resolve("src")).resolve("lib.rs"), "");
        tool(project, "cargo", "generate-lockfile");
        found(project.resolve("Cargo.lock"), "TEST-crates.io");
    }

    @Test
    void go() throws Exception {
        final var project = project("go");
        tool(project, "go", "mod", "init", "example.com/demo");
        tool(project, "go", "get", "golang.org/x/text@v0.3.5");
        found(project.resolve("go.mod"), "TEST-go");
    }

    private static final String PYPROJECT = "[project]\nname = \"demo\"\nversion = \"0.1.0\"\nrequires-python = \">=3.9,<4\"\ndependencies = [\"jinja2==2.11.2\"]\n";

    @Test
    void poetry() throws Exception {
        final var project = project("poetry");
        Files.writeString(project.resolve("pyproject.toml"), PYPROJECT);
        tool(project, "poetry", "lock", "--no-interaction");
        found(project.resolve("poetry.lock"), "TEST-pypi");
    }

    @Test
    void uv() throws Exception {
        final var project = project("uv");
        Files.writeString(project.resolve("pyproject.toml"), PYPROJECT);
        tool(project, "uv", "lock");
        found(project.resolve("uv.lock"), "TEST-pypi");
    }

    @Test
    void pipCompile() throws Exception {
        final var project = project("pip");
        Files.writeString(project.resolve("requirements.in"), "jinja2==2.11.2\n");
        tool(project, "pip-compile", "--generate-hashes", "--output-file", "requirements.txt", "requirements.in");
        found(project.resolve("requirements.txt"), "TEST-pypi");
    }

    @Test
    void gradle() throws Exception {
        final var project = project("gradle");
        Files.writeString(project.resolve("settings.gradle"), "rootProject.name = 'demo'\n");
        Files.writeString(project.resolve("build.gradle"), """
                plugins { id 'java' }
                repositories { mavenCentral() }
                dependencyLocking { lockAllConfigurations() }
                dependencies { implementation 'commons-io:commons-io:2.6' }
                """);
        tool(project, "gradle", "dependencies", "--write-locks", "--no-daemon", "--quiet");
        found(project.resolve("gradle.lockfile"), "TEST-maven");
    }

    @Test
    void theSbomOfSyftIsScannedAndTakesAVexStatement() throws Exception {
        final var catalogFile = Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), dir.resolve("catalog.toml"));
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("app"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("app"), Map.of()), NOW);
        final var store = new ToolStore(dir.resolve("syft-home").resolve("tools"));
        final var installed = new Installer(store, Fetcher.http(), new LocalProcessRuntime(), Installer.currentPlatform())
                .install(Catalog.load(catalogFile, Set.of(publicKey)).find("syft"), null, null, NOW);
        assertTrue(installed.healthChecked(), "syft version ran");

        final var project = project("syft");
        packageLock(project);
        final var sbom = dir.resolve("syft.cdx.json");
        final var syft = new ArrayList<Path>();
        try (var files = Files.walk(store.root())) {
            files.filter(f -> f.getFileName().toString().matches("syft(\\.exe)?") && Files.isRegularFile(f)).forEach(syft::add);
        }
        assertEquals(1, syft.size(), syft.toString());
        tool(project, syft.get(0).toString(), "scan", "dir:.", "-o", "cyclonedx-json=" + sbom);

        final var result = nabu("scan", "--sbom", sbom.toString());
        System.out.println("LockFileRealToolsTest: syft: " + result.err().strip());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("TEST-npm in lodash 4.17.15"), result.out() + result.err());
        assertTrue(result.err().contains("findings, complete"), result.err());

        final var statements = Files.writeString(dir.resolve(Vex.FILE), "[[statement]]\nvulnerability = \"TEST-npm\"\ncomponent = \"pkg:npm/lodash@4.17.15\"\n"
                + "status = \"under_investigation\"\nowner = \"o\"\ndate = 2026-12-31\n");
        final var document = Vex.write(SbomReader.read(sbom), Vex.read(statements), NOW);
        assertEquals(1, document.statements(), document.json());
    }
}
