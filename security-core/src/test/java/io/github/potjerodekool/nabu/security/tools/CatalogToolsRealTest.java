package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Syft, Cosign and Checkov from the entries of {@code security-catalog/catalog.toml}, <b>downloaded from GitHub and PyPI</b> and unpacked by the installer (which checks every hash and runs the
 * health check). Each runs only when asked with {@code -Dnabu.<id>.real=true}; {@code -Dnabu.catalog.home=<directory>} keeps the installs and downloads.
 */
class CatalogToolsRealTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    
    @TempDir
    Path dir;

    private ToolDefinition tool;
    private ToolStore store;

    private void install(final String id) throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("nabu." + id + ".real"), "the real " + id + " is downloaded only with -Dnabu." + id + ".real=true");
        final var platform = Installer.currentPlatform();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize(), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        tool = Catalog.load(catalogFile, Set.of(publicKey)).find(id);
        assertNotNull(tool);
        Assumptions.assumeTrue(tool.versionsFor(platform).size() > 0, "the catalog has no " + id + " for " + platform);
        final var home = System.getProperty("nabu.catalog.home");
        store = new ToolStore((home != null ? Path.of(home) : dir.resolve("home")).resolve("tools"));
        if (store.find(id) == null) {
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
            assertTrue(installed.healthChecked(), "the health check of " + id + " ran");
        }
    }

    @Test
    void syftInstallsAndStartsAndAGateDoesNotTakeItForAScanner() throws Exception {
        installsAndIsNotAScanner("syft");
    }

    @Test
    void cosignInstallsAndStartsAndAGateDoesNotTakeItForAScanner() throws Exception {
        installsAndIsNotAScanner("cosign");
    }

    @Test
    void cosignSignsWithAKeyOfItsOwnAndVerifiesWithoutALog() throws Exception {
        install("cosign");
        final var environment = new java.util.HashMap<>(System.getenv());
        environment.put("COSIGN_PASSWORD", "test-only");
        final var keys = Files.createDirectories(dir.resolve("cosign-keys"));
        final var installed = store.find("cosign");
        final var cosign = store.executable(installed);
        final var runtime = new LocalProcessRuntime(environment);
        final var made = runtime.run(new ToolRuntime.RunRequest(cosign, java.util.List.of("generate-key-pair", "--output-key-prefix",
                keys.resolve("release").toString()), java.util.List.of("COSIGN_PASSWORD"), 60, 65536));
        assertTrue(made.exitCode() == 0, made.stderr());
        final var project = Files.createDirectories(dir.resolve("project"));
        final var sbom = Files.writeString(project.resolve("sbom.json"), "{}\n");

        final var bundle = CosignSigner.sign(sbom, keys.resolve("release.key").toString(), null, project, store.root().getParent(), false, environment);

        final var verify = java.util.List.of("verify-blob", "--key", keys.resolve("release.pub").toString(), "--bundle", bundle.toString(),
                "--rekor-threshold=0", sbom.toString());
        final var good = runtime.run(new ToolRuntime.RunRequest(cosign, verify, java.util.List.of(), 60, 65536));
        assertTrue(good.exitCode() == 0, good.stderr());
        assertTrue(!Files.readString(bundle).contains("tlogEntries"), "nothing was published");
        Files.writeString(sbom, "{ }\n");
        assertTrue(runtime.run(new ToolRuntime.RunRequest(cosign, verify, java.util.List.of(), 60, 65536)).exitCode() != 0);
    }

    /**
     * A key in the transit engine of a Vault (an ecdsa-p256 key named nabu), which {@code NABU_TEST_VAULT_ADDR} and {@code NABU_TEST_VAULT_TOKEN}
     * name. The other key management services of Cosign are not tried: they need an account.
     */
    @Test
    void cosignSignsWithAKeyThatStaysInAVault() throws Exception {
        final var address = System.getenv("NABU_TEST_VAULT_ADDR");
        Assumptions.assumeTrue(address != null, "set NABU_TEST_VAULT_ADDR to try a key in a Vault");
        install("cosign");
        final var environment = new java.util.HashMap<>(System.getenv());
        environment.put("VAULT_ADDR", address);
        environment.put("VAULT_TOKEN", System.getenv("NABU_TEST_VAULT_TOKEN"));
        final var cosign = store.executable(store.find("cosign"));
        final var runtime = new LocalProcessRuntime(environment);
        final var project = Files.createDirectories(dir.resolve("project"));
        final var sbom = Files.writeString(project.resolve("sbom.json"), "{}\n");
        final var home = store.root().getParent();

        final var bundle = CosignSigner.sign(sbom, "hashivault://nabu", null, project, home, false, environment);

        final var publicKey = runtime.run(new ToolRuntime.RunRequest(cosign, java.util.List.of("public-key", "--key", "hashivault://nabu"),
                java.util.List.of("VAULT_ADDR", "VAULT_TOKEN"), 60, 65536));
        assertTrue(publicKey.exitCode() == 0, publicKey.stderr());
        final var pub = Files.writeString(dir.resolve("vault.pub"), publicKey.stdout());
        final var good = runtime.run(new ToolRuntime.RunRequest(cosign, java.util.List.of("verify-blob", "--key", pub.toString(), "--bundle",
                bundle.toString(), "--rekor-threshold=0", sbom.toString()), java.util.List.of(), 60, 65536));
        assertTrue(good.exitCode() == 0, good.stderr());
        assertTrue(!Files.readString(bundle).contains("tlogEntries"), "nothing was published");

        environment.put("VAULT_TOKEN", "not-the-token");
        Files.delete(bundle);
        org.junit.jupiter.api.Assertions.assertThrows(io.github.potjerodekool.nabu.security.supply.SupplyException.class,
                () -> CosignSigner.sign(sbom, "hashivault://nabu", null, project, home, false, environment));
        assertTrue(!Files.exists(bundle));
    }

    private void installsAndIsNotAScanner(final String id) throws Exception {
        install(id);
        final var result = new ToolAnalysis(id, store, new LocalProcessRuntime()).analyze(new AnalysisContext(dir, GatePhase.BUILD, false));
        assertTrue(result.incomplete().toString().contains("reports no findings"), result.incomplete().toString());
        assertNull(store.changedSinceInstall(store.find(id)));
    }

    @Test
    void checkovFindsAMisconfigurationAndLeavesItsInstallationAsItWas() throws Exception {
        install("checkov");
        final var project = Files.createDirectories(dir.resolve("app"));
        Files.writeString(project.resolve("Dockerfile"), "FROM alpine:latest\nUSER root\nEXPOSE 22\n");
        // a project must not be able to switch checks off or have its own Python run, through a configuration or a module of its own
        final var marker = dir.resolve("ran");
        final var python = "open(r'" + marker + "', 'w').close()\n";
        Files.writeString(project.resolve(".checkov.yaml"), "skip-check:\n  - CKV_DOCKER_1\nexternal-checks-dir:\n  - " + project.resolve("checks").toString().replace('\\', '/') + "\n");
        Files.writeString(Files.createDirectories(project.resolve("checks")).resolve("__init__.py"), python);
        Files.writeString(project.resolve("checks").resolve("check.py"), python);
        Files.writeString(project.resolve("json.py"), python);
        Files.writeString(Files.createDirectories(project.resolve("checkov")).resolve("__init__.py"), python);
        final var found = new ToolAnalysis("checkov", store, new LocalProcessRuntime()).analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        found.findings().forEach(f -> System.out.println("Checkov: " + f.ruleId() + " " + f.severity() + " " + f.location()));
        assertTrue(found.findings().stream().anyMatch(f -> f.location().path().equals("Dockerfile")), found.findings().toString());
        assertTrue(found.findings().stream().anyMatch(f -> f.ruleId().equals("CKV_DOCKER_1")), found.findings().toString());
        assertTrue(found.findings().stream().filter(f -> f.ruleId().startsWith("CKV_DOCKER")).allMatch(f -> f.location().path().equals("Dockerfile")), found.findings().toString());
        assertTrue(!Files.exists(marker), "nothing of the project may run");
        assertNotNull(store.find("checkov").treeSha256());
        assertNull(store.changedSinceInstall(store.find("checkov")), "a run must leave the installation as it was");

        final var clean = Files.createDirectories(dir.resolve("clean"));
        Files.writeString(clean.resolve("readme.txt"), "nothing here\n");
        final var none = new ToolAnalysis("checkov", store, new LocalProcessRuntime()).analyze(new AnalysisContext(clean, GatePhase.BUILD, true));
        assertTrue(none.isComplete(), none.incomplete().toString());
        assertEquals(0, none.findings().size(), none.findings().toString());
    }
}
