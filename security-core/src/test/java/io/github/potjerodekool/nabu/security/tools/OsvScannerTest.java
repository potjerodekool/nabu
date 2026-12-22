package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real OSV-Scanner, from the entry of {@code security-catalog/catalog.toml}. It runs only where the release binary of this platform has been
 * downloaded and named by {@code -Dnabu.osvscanner.binary=<file>} (or {@code NABU_OSVSCANNER_BINARY}); otherwise it is skipped. <b>It uses the network</b>:
 * OSV-Scanner asks api.osv.dev for the advisories of the packages in a lock file of the test (the name and version of one public npm package).
 */
class OsvScannerTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String LOCK = "{\"name\":\"demo\",\"version\":\"1.0.0\",\"lockfileVersion\":3,\"requires\":true,\"packages\":{"
            + "\"\":{\"name\":\"demo\",\"version\":\"1.0.0\",\"dependencies\":{\"minimist\":\"0.0.8\"}},"
            + "\"node_modules/minimist\":{\"version\":\"0.0.8\",\"resolved\":\"https://registry.npmjs.org/minimist/-/minimist-0.0.8.tgz\"}}}";

    @TempDir
    Path dir;

    private Path binary() {
        final var name = System.getProperty("nabu.osvscanner.binary", System.getenv("NABU_OSVSCANNER_BINARY"));
        Assumptions.assumeTrue(name != null && Files.isRegularFile(Path.of(name)), "no OSV-Scanner binary given (-Dnabu.osvscanner.binary=<file>)");
        return Path.of(name);
    }

    private ToolStore install(final Path binary) throws Exception {
        final var platform = Installer.currentPlatform();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        final var tool = Catalog.load(catalogFile, Set.of(publicKey)).find("osv-scanner");
        final var artifact = tool.version("2.8.1").forPlatform(platform);
        Assumptions.assumeTrue(artifact != null, "the catalog has no OSV-Scanner for " + platform);
        final Fetcher fetcher = (uri, target, expected) -> {
            assertEquals(artifact.url(), uri.toString());
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.copy(binary, target);
            return Signatures.sha256(target);
        };
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        assertTrue(new Installer(store, fetcher, new LocalProcessRuntime(), platform).install(tool, null, null, NOW).healthChecked(), "osv-scanner --version ran");
        return store;
    }

    private Path vulnerableProject(final String name) throws Exception {
        final var project = Files.createDirectories(dir.resolve(name));
        Files.writeString(project.resolve("package-lock.json"), LOCK);
        return project;
    }

    @Test
    void theCatalogHashMatchesTheRealBinaryAndAVulnerableDependencyIsFound() throws Exception {
        final var store = install(binary());
        final var analysis = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime());
        final var project = vulnerableProject("vulnerable");

        final var found = analysis.analyze(new AnalysisContext(project, GatePhase.BUILD, false));
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertTrue(found.findings().size() >= 2, found.findings().toString());
        final var ids = found.findings().stream().map(f -> f.ruleId()).toList();
        assertTrue(ids.contains("CVE-2020-7598") && ids.contains("CVE-2021-44906"), ids.toString());
        for (final var f : found.findings()) {
            assertEquals(FindingCategory.VULNERABILITY, f.category());
            assertEquals("package-lock.json", f.location().path());
            assertEquals("osv-scanner", f.sourceTool());
        }
        assertTrue(found.findings().stream().anyMatch(f -> f.severity() == Severity.CRITICAL), "CVE-2021-44906 has a score of 9.8");
        final var fingerprints = found.findings().stream().map(f -> f.fingerprint()).distinct().count();
        assertEquals(found.findings().size(), fingerprints, "every advisory in this package has a fingerprint of its own");

        // it needs the network: an offline run is INCOMPLETE and does not start it
        final var offline = analysis.analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(offline.incomplete().get(0).contains("needs the network and this run is offline"), offline.incomplete().toString());

        // a directory without anything it can read is not a pass: exit code 128
        final var empty = Files.createDirectories(dir.resolve("empty"));
        Files.writeString(empty.resolve("readme.txt"), "nothing\n");
        final var nothing = analysis.analyze(new AnalysisContext(empty, GatePhase.BUILD, false));
        assertTrue(nothing.incomplete().get(0).contains("exited with 128"), nothing.incomplete().toString());
    }

    @Test
    void theConfigurationOfTheOrganizationDecidesWhichAdvisoriesAreIgnoredNotTheProject() throws Exception {
        final var store = install(binary());
        final var project = vulnerableProject("ignoring");
        Files.writeString(project.resolve("osv-scanner.toml"), "[[IgnoredVulns]]\nid = \"CVE-2020-7598\"\nreason = \"the project says so\"\n\n"
                + "[[IgnoredVulns]]\nid = \"CVE-2021-44906\"\nreason = \"the project says so\"\n");
        final var context = new AnalysisContext(project, GatePhase.BUILD, false);

        final var own = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime()).analyze(context);
        assertTrue(own.isComplete(), own.incomplete().toString());
        assertEquals(0, own.findings().size(), "the project ignored both advisories itself");

        final var organization = Files.writeString(dir.resolve("org-osv.toml"), "# the configuration of the organization ignores nothing\n");
        final var org = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime(), organization).analyze(context);
        assertTrue(org.isComplete(), org.incomplete().toString());
        assertTrue(org.findings().size() >= 2, org.findings().toString());
        assertNotEquals(0, org.findings().size());
    }
}
