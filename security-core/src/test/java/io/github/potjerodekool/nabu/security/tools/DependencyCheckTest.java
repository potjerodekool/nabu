package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real OWASP Dependency-Check, from the entry of {@code security-catalog/catalog.toml}: a zip of 30 MB, <b>downloaded from GitHub</b>, and a database of the NVD (about 200 MB) that
 * {@code nabu security tools update-data} fetches. It runs only with {@code -Dnabu.dependencycheck.real=true}; otherwise it is skipped.
 * <ul>
 *   <li>{@code -Dnabu.dependencycheck.home=<directory>} keeps the install, its downloads and <b>the data</b> there, so that a second run neither downloads nor updates (the data is used while it is not older than the 7 days of the entry);</li>
 *   <li>the NVD key is taken from the environment variable {@code NVD_API_KEY} (the entry names it); without it the first update takes hours, and the test is skipped when there is no data and no key;</li>
 *   <li>{@code -Dnabu.dependencycheck.repository=<directory>} is a Maven repository with commons-io 2.6 and jackson-databind 2.11.4 (default: {@code ~/.m2/repository}).</li>
 * </ul>
 * Needs a Java on the machine ({@code JAVA_HOME} or the PATH).
 */
class DependencyCheckTest {

    private static final Instant NOW = Instant.parse("2026-12-24T10:00:00Z");

    @TempDir
    Path dir;

    private ToolDefinition tool;
    private ToolStore store;
    private Path home;

    private void install() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("nabu.dependencycheck.real"), "the real Dependency-Check is downloaded only with -Dnabu.dependencycheck.real=true");
        final var platform = Installer.currentPlatform();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        tool = Catalog.load(catalogFile, Set.of(publicKey)).find("dependency-check");
        assertNotNull(tool);
        Assumptions.assumeTrue(tool.versionsFor(platform).size() > 0, "the catalog has no Dependency-Check for " + platform);
        final var given = System.getProperty("nabu.dependencycheck.home");
        home = given != null ? Path.of(given).toAbsolutePath() : dir.resolve("home");
        store = new ToolStore(home.resolve("tools"));
        if (store.find("dependency-check") == null) {
            final var kept = Files.createDirectories(home.resolve("downloads"));
            final Fetcher cached = (uri, target, expected) -> {
                final var copy = kept.resolve(Signatures.sha256(uri.toString().getBytes(StandardCharsets.UTF_8)));
                if (!Files.isRegularFile(copy)) {
                    Fetcher.http().fetch(uri, copy, expected);
                }
                Files.createDirectories(target.toAbsolutePath().getParent());
                Files.copy(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return Signatures.sha256(target);
            };
            final var installed = new Installer(store, cached, new LocalProcessRuntime(), platform).install(tool, null, null, NOW);
            assertTrue(installed.healthChecked(), "dependency-check --version ran");
        }
    }

    private void data() {
        final var updated = store.dataUpdated("dependency-check");
        if (updated != null && Duration.between(updated, Instant.now()).toDays() < 7) {
            return;
        }
        Assumptions.assumeTrue(System.getenv("NVD_API_KEY") != null && !System.getenv("NVD_API_KEY").isBlank(),
                "no data yet and no NVD_API_KEY: the first update takes hours without a key");
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = ToolsCommand.run(List.of("update-data", "dependency-check"), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), home, System.getenv(), Fetcher.http(), new LocalProcessRuntime(), Installer.currentPlatform(), Instant.now());
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertFalse((out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8)).contains(System.getenv("NVD_API_KEY")), "the key is shown nowhere");
    }

    private Path jar(final Path repository, final String group, final String artifact, final String version) {
        final var file = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version).resolve(artifact + "-" + version + ".jar");
        Assumptions.assumeTrue(Files.isRegularFile(file), file + " is not there (give a repository with -Dnabu.dependencycheck.repository)");
        return file;
    }

    @Test
    void theCatalogHashMatchesTheRealZipAndDependencyCheckFindsTheAdvisoriesOfTheJarsOfTheLock() throws Exception {
        install();
        data();
        final var repository = Path.of(System.getProperty("nabu.dependencycheck.repository", System.getProperty("user.home") + "/.m2/repository"));
        final var io = jar(repository, "commons-io", "commons-io", "2.6");
        final var jackson = jar(repository, "com.fasterxml.jackson.core", "jackson-databind", "2.11.4");
        final var project = Files.createDirectories(dir.resolve("app"));
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n"
                + "artifact commons-io:commons-io:2.6 compile " + Signatures.sha256(io) + "\n"
                + "artifact com.fasterxml.jackson.core:jackson-databind:2.11.4 runtime " + Signatures.sha256(jackson) + "\n");

        final var installed = store.find("dependency-check");
        assertNotNull(installed.treeSha256());
        assertTrue(installed.data() != null && installed.data().keyEnv().equals("NVD_API_KEY"), "the registry has the name of the variable");
        assertFalse(store.dataDirectory("dependency-check").startsWith(store.directory("dependency-check", installed.version(), installed.platform())), "the data is not in the installation");

        final var found = new ToolAnalysis("dependency-check", store, new LocalProcessRuntime(), null, repository).analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        found.findings().forEach(f -> System.out.println("DependencyCheckTest: " + f.category() + " " + f.ruleId() + " " + f.severity() + " " + f.location()));
        assertTrue(found.findings().stream().allMatch(f -> f.category() == FindingCategory.VULNERABILITY));
        final var ids = found.findings().stream().map(f -> f.ruleId()).collect(java.util.stream.Collectors.toSet());
        assertTrue(ids.contains("CVE-2021-29425"), "commons-io 2.6: " + ids);
        assertTrue(ids.contains("CVE-2022-42003"), "jackson-databind 2.11.4: " + ids);
        assertNull(store.changedSinceInstall(installed), "a run must leave the installation as it was");
    }
}
