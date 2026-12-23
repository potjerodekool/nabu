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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real Semgrep, from the entry of {@code security-catalog/catalog.toml}: a Python of python-build-standalone and about 80 wheels, <b>downloaded from
 * GitHub and PyPI</b> (150 to 250 MB) and unpacked by the installer. It runs only when asked with {@code -Dnabu.semgrep.real=true}; otherwise it is skipped.
 * {@code -Dnabu.semgrep.home=<directory>} keeps the install there, so that a second run does not download it again.
 */
class SemgrepTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String RULES = "rules:\n  - id: no-eval\n    pattern: eval(...)\n    message: do not use eval\n    languages: [javascript]\n    severity: ERROR\n";

    @TempDir
    Path dir;

    private ToolDefinition tool;
    private ToolStore store;

    private void install() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("nabu.semgrep.real"), "the real Semgrep is downloaded only with -Dnabu.semgrep.real=true");
        final var platform = Installer.currentPlatform();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        tool = Catalog.load(catalogFile, Set.of(publicKey)).find("semgrep");
        assertNotNull(tool);
        Assumptions.assumeTrue(tool.versionsFor(platform).size() > 0, "the catalog has no Semgrep for " + platform);
        final var home = System.getProperty("nabu.semgrep.home");
        store = new ToolStore((home != null ? Path.of(home) : dir.resolve("home")).resolve("tools"));
        if (store.find("semgrep") == null) {
            // the files are kept next to the install, so that a second try does not download them again; the installer checks every hash anyway
            final var kept = Files.createDirectories(store.root().resolveSibling("downloads"));
            final Fetcher cached = (uri, target, expected) -> {
                final var copy = kept.resolve(Signatures.sha256(uri.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                if (!Files.isRegularFile(copy)) {
                    Fetcher.http().fetch(uri, copy, expected);
                }
                Files.createDirectories(target.toAbsolutePath().getParent());
                Files.copy(copy, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return Signatures.sha256(target);
            };
            final var installed = new Installer(store, cached, new LocalProcessRuntime(), platform).install(tool, null, null, NOW);
            assertTrue(installed.healthChecked(), "python -s -m semgrep.console_scripts.pysemgrep --version ran");
        }
    }

    @Test
    void theCatalogHashesMatchTheRealFilesAndSemgrepFindsWhatTheRulesFile() throws Exception {
        install();
        final var project = Files.createDirectories(dir.resolve("app"));
        Files.writeString(project.resolve("app.js"), "const x = eval('1 + 1');\nconsole.log(x);\n");
        Files.writeString(project.resolve("ok.js"), "console.log('fine');\n");
        final var rules = Files.writeString(dir.resolve("rules.yml"), RULES);
        final var analysis = new ToolAnalysis("semgrep", store, new LocalProcessRuntime(), rules);

        final var found = analysis.analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(1, found.findings().size(), found.findings().toString());
        final var finding = found.findings().get(0);
        assertTrue(finding.ruleId().endsWith("no-eval"), finding.ruleId());
        assertEquals(FindingCategory.CODE, finding.category());
        assertEquals("app.js", finding.location().path());
        assertEquals(1, finding.location().line());
        assertEquals("semgrep", finding.sourceTool());

        // running Semgrep does not change its installation, and the whole installation (the Python and every wheel) is compared on every run
        final var installed = store.find("semgrep");
        assertNotNull(installed.treeSha256());
        final long started = System.nanoTime();
        assertNull(store.changedSinceInstall(installed), "a run must leave the installation as it was");
        System.out.println("SemgrepTest: the check of the whole installation took " + (System.nanoTime() - started) / 1_000_000 + " ms, files in the manifest: "
                + Files.readAllLines(store.manifestFile("semgrep", installed.version(), installed.platform())).size());

        // without a rules file Semgrep has nothing to look for: that is not a pass
        final var withoutRules = new ToolAnalysis("semgrep", store, new LocalProcessRuntime()).analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertFalse(withoutRules.isComplete(), "a run without rules must not count as a pass");
        assertTrue(withoutRules.incomplete().get(0).contains("cannot run without a configuration"), withoutRules.incomplete().toString());
    }
}
