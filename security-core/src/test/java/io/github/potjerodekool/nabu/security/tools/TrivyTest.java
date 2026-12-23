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
 * The real Trivy, from the entry of {@code security-catalog/catalog.toml}: one release archive of 50 MB, <b>downloaded from GitHub</b> and unpacked by the installer. It runs only when asked with {@code -Dnabu.trivy.real=true}; otherwise it is skipped.
 * {@code -Dnabu.trivy.home=<directory>} keeps the install there, so that a second run does not download it again.
 */
class TrivyTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    
    @TempDir
    Path dir;

    private ToolDefinition tool;
    private ToolStore store;

    private void install() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("nabu.trivy.real"), "the real Trivy is downloaded only with -Dnabu.trivy.real=true");
        final var platform = Installer.currentPlatform();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        tool = Catalog.load(catalogFile, Set.of(publicKey)).find("trivy");
        assertNotNull(tool);
        Assumptions.assumeTrue(tool.versionsFor(platform).size() > 0, "the catalog has no Trivy for " + platform);
        final var home = System.getProperty("nabu.trivy.home");
        store = new ToolStore((home != null ? Path.of(home) : dir.resolve("home")).resolve("tools"));
        if (store.find("trivy") == null) {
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
            assertTrue(installed.healthChecked(), "python -s -m trivy.console_scripts.pytrivy --version ran");
        }
    }

    @Test
    void theCatalogHashesMatchTheRealFilesAndTrivyFindsMisconfigurationsAndSecretsAndKeepsNoSecret() throws Exception {
        install();
        final var project = Files.createDirectories(dir.resolve("app"));
        Files.writeString(project.resolve("Dockerfile"), "FROM alpine:3.20\nRUN echo hello\n");
        Files.writeString(project.resolve("config.properties"), "aws_access_key_id = AKIAIOSFODNN7ZZZZZZZ\naws_secret_access_key = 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\n");
        Files.writeString(project.resolve("readme.txt"), "nothing here\n");
        final var found = new ToolAnalysis("trivy", store, new LocalProcessRuntime()).analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        found.findings().forEach(f -> System.out.println("TrivyTest: " + f.category() + " " + f.ruleId() + " " + f.severity() + " " + f.location()));
        assertTrue(found.findings().stream().anyMatch(f -> f.category() == FindingCategory.CONFIGURATION && f.location().path().equals("Dockerfile")), found.findings().toString());
        assertTrue(found.findings().stream().anyMatch(f -> f.category() == FindingCategory.SECRET && f.location().path().equals("config.properties")), found.findings().toString());
        assertFalse(found.findings().toString().contains("AKIAIOSFODNN7ZZZZZZZ"), "a secret is not kept");
        assertFalse(found.findings().toString().contains("wJalrXUtnFEMI"), "a secret is not kept");

        final var installed = store.find("trivy");
        assertNotNull(installed.treeSha256());
        assertNull(store.changedSinceInstall(installed), "a run must leave the installation as it was");

        final var clean = Files.createDirectories(dir.resolve("clean"));
        Files.writeString(clean.resolve("readme.txt"), "nothing here\n");
        final var none = new ToolAnalysis("trivy", store, new LocalProcessRuntime()).analyze(new AnalysisContext(clean, GatePhase.BUILD, true));
        assertTrue(none.isComplete(), none.incomplete().toString());
        assertEquals(0, none.findings().size(), none.findings().toString());
    }
}
