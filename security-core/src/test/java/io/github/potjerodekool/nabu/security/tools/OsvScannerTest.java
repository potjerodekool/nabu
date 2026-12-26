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
import java.util.List;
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
    void aPomWithAnUnpublishedModuleIsReadWithoutTransitiveResolution() throws Exception {
        final var store = install(binary());
        final var project = Files.createDirectories(dir.resolve("snapshots"));
        Files.writeString(project.resolve("pom.xml"), "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>"
                + "<groupId>com.example</groupId><artifactId>app</artifactId><version>1.0-SNAPSHOT</version><dependencies><dependency>"
                + "<groupId>com.example</groupId><artifactId>nabu-no-such-module</artifactId><version>1.0-SNAPSHOT</version></dependency></dependencies></project>");
        final var context = new AnalysisContext(project, GatePhase.BUILD, false);

        final var resolved = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime()).analyze(context);
        assertTrue(!resolved.isComplete(), "the module is nowhere to be found");

        // with a finding in what the pom names, OSV-Scanner exits with 1; the run is still not complete
        final var pom = project.resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace("</dependencies>", "<dependency><groupId>org.apache.logging.log4j</groupId>"
                + "<artifactId>log4j-core</artifactId><version>2.14.1</version></dependency></dependencies>"));
        final var partial = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime()).analyze(context);
        assertTrue(!partial.findings().isEmpty(), "what was found stays");
        assertTrue(!partial.isComplete() && partial.incomplete().get(0).contains("did not look at everything"), partial.incomplete().toString());

        final var direct = new ToolAnalysis("osv-scanner", store, new LocalProcessRuntime()).withoutTransitiveResolution().analyze(context);
        assertTrue(direct.isComplete(), direct.incomplete().toString());
        assertTrue(!direct.findings().isEmpty(), direct.findings().toString());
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

    private record Gate(int code, String out, String err) {
    }

    /** Runs the build gate of a project directory that gets a module, a lock and the policy; the home has the installed tools and the data of the built-in check. */
    private Gate gate(final Path project, final String policy) throws Exception {
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n" + policy);
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core").resolve("module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n");
        final var record = dir.resolve("r.json");
        Files.writeString(record, "{\"id\":\"GHSA-x\",\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"other:other\"},\"ranges\":[{\"type\":\"ECOSYSTEM\","
                + "\"events\":[{\"introduced\":\"0\"},{\"fixed\":\"1\"}]}]}]}");
        new io.github.potjerodekool.nabu.security.osv.OsvStore(dir.resolve("home").resolve("security").resolve("osv")).importOsv(record, "fixture", "", NOW);
        final var out = new java.io.ByteArrayOutputStream();
        final var err = new java.io.ByteArrayOutputStream();
        final int code = io.github.potjerodekool.nabu.security.gate.GateCommand.run("gate", List.of("build", "--project", project.toString()),
                new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8), new java.io.PrintStream(err, true, java.nio.charset.StandardCharsets.UTF_8),
                dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Gate(code, out.toString(java.nio.charset.StandardCharsets.UTF_8), err.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static final String POLICY = "[security]\nprofile = \"standard\"\n\n[security.tools]\ndependency-scan = [\"osv-scanner\"]\noffline = false\n";

    @Test
    void theBuildGateRunsOsvScannerFromThePolicyAndBlocksOnWhatItFinds() throws Exception {
        install(binary());
        final var blocked = gate(vulnerableProject("blocked"), POLICY);
        assertEquals(1, blocked.code(), blocked.out() + blocked.err());
        assertTrue(blocked.out().contains("build gate: FAIL (blocks)"), blocked.out());
        assertTrue(blocked.out().contains("CVE-2021-44906 at package-lock.json (osv-scanner)"), blocked.out());
        assertTrue(blocked.out().contains("osv-scanner (dependency-scan): ") && blocked.out().contains(" findings"), blocked.out());

        // a lock file without a known advisory passes (a package that is not in the database as vulnerable: this very test project)
        final var clean = Files.createDirectories(dir.resolve("clean-lock"));
        Files.writeString(clean.resolve("package-lock.json"), LOCK.replace("minimist", "nabu-no-such-package-0").replace("0.0.8", "1.0.0"));
        final var passed = gate(clean, POLICY);
        assertEquals(0, passed.code(), passed.out() + passed.err());
        assertTrue(passed.out().contains("build gate: PASS") && passed.out().contains("osv-scanner (dependency-scan): 0 findings"), passed.out());
    }

    @Test
    void theBuildGateIsIncompleteWhenOsvScannerHasNothingItCanReadOrTheRunIsOffline() throws Exception {
        install(binary());
        final var nabuOnly = Files.createDirectories(dir.resolve("nabu-only"));
        final var empty = gate(nabuOnly, POLICY);
        assertEquals(1, empty.code(), empty.out());
        assertTrue(empty.out().contains("INCOMPLETE") && empty.out().contains("osv-scanner exited with 128"), empty.out());

        // the default is offline: a tool that needs the network is not run, and the gate is not a pass
        final var offline = gate(vulnerableProject("offline"), POLICY.replace("offline = false\n", ""));
        assertEquals(1, offline.code());
        assertTrue(offline.out().contains("osv-scanner needs the network and this run is offline"), offline.out());
    }

    @Test
    void theBuildGateDoesNotRunOsvScannerWhenItDiffersFromItsPin() throws Exception {
        install(binary());
        final var project = vulnerableProject("pinned");
        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\ntool osv-scanner 2.7.0 " + Installer.currentPlatform() + " " + "0".repeat(64) + "\n");
        final var result = gate(project, POLICY);
        assertEquals(1, result.code());
        assertTrue(result.out().contains("osv-scanner 2.8.1 is installed, but nabu.tools.lock pins 2.7.0") && !result.out().contains("CVE-2021-44906"), result.out());

        // pinned as installed: it runs
        final var installed = new ToolStore(dir.resolve("home").resolve("tools")).find("osv-scanner");
        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\ntool osv-scanner 2.8.1 " + Installer.currentPlatform() + " " + installed.sha256() + "\n");
        assertTrue(gate(project, POLICY).out().contains("CVE-2021-44906"));
    }
}
