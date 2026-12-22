package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real Gitleaks, from the entry of {@code security-catalog/catalog.toml}. It runs only where the release archive of this platform has been
 * downloaded and named by {@code -Dnabu.gitleaks.archive=<file>} (or the environment variable {@code NABU_GITLEAKS_ARCHIVE}); otherwise it is skipped. The
 * archive is served by a fake downloader under the url of the catalog, so the SHA-256 in the catalog is checked against the real file.
 */
class GitleaksTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String TOKEN = "ghp_R2D2C3PO9876543210abcdefghijklmnopqr";

    @TempDir
    Path dir;

    private Path archive() {
        final var name = System.getProperty("nabu.gitleaks.archive", System.getenv("NABU_GITLEAKS_ARCHIVE"));
        Assumptions.assumeTrue(name != null && Files.isRegularFile(Path.of(name)), "no Gitleaks archive given (-Dnabu.gitleaks.archive=<file>)");
        return Path.of(name);
    }

    /** Installs gitleaks from the catalog in {@code home/tools} and returns the store. */
    private ToolStore install(final Path archive) throws Exception {
        final var platform = Installer.currentPlatform();
        final var source = Path.of("..", "security-catalog", "catalog.toml").toAbsolutePath().normalize();
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(source, catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        final var catalog = Catalog.load(catalogFile, java.util.Set.of(publicKey));
        assertTrue(catalog.signed());
        final var tool = catalog.find("gitleaks");
        final var artifact = tool.version("8.30.1").forPlatform(platform);
        Assumptions.assumeTrue(artifact != null, "the catalog has no Gitleaks for " + platform);
        final Fetcher fetcher = (uri, target, expected) -> {
            assertEquals(artifact.url(), uri.toString());
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.copy(archive, target);
            return Signatures.sha256(target);
        };
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var installed = new Installer(store, fetcher, new LocalProcessRuntime(), platform).install(tool, null, null, NOW);
        assertTrue(installed.healthChecked(), "gitleaks version ran");
        return store;
    }

    private Path projectWithSecret() throws Exception {
        final var project = Files.createDirectories(dir.resolve("scan-secret").resolve("src"));
        Files.writeString(project.resolve("A.java"), "class A {\n  String token = \"" + TOKEN + "\";\n}\n");
        return project.getParent();
    }

    private Path cleanProject() throws Exception {
        final var project = Files.createDirectories(dir.resolve("scan-clean"));
        Files.writeString(project.resolve("B.java"), "class B { int x = 1; }\n");
        return project;
    }

    @Test
    void theCatalogHashMatchesTheRealArchiveAndTheToolFindsASecretWithoutKeepingIt() throws Exception {
        final var store = install(archive());
        final var analysis = new ToolAnalysis("gitleaks", store, new LocalProcessRuntime());

        final var found = analysis.analyze(new AnalysisContext(projectWithSecret(), GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(1, found.findings().size(), found.findings().toString());
        final var finding = found.findings().get(0);
        assertEquals("github-pat", finding.ruleId());
        assertEquals(FindingCategory.SECRET, finding.category());
        assertEquals(Severity.HIGH, finding.severity());
        assertEquals("src/A.java", finding.location().path());
        assertEquals(2, finding.location().line());
        assertNull(finding.originalResult(), "the result of a secret scanner is not kept");
        assertFalse(finding.toString().contains(TOKEN), "the secret is not in the finding");

        final var clean = analysis.analyze(new AnalysisContext(cleanProject(), GatePhase.BUILD, true));
        assertTrue(clean.isComplete(), clean.incomplete().toString());
        assertTrue(clean.findings().isEmpty(), clean.findings().toString());
    }

    @Test
    void theBuildGateBlocksOnASecretAndPassesWithoutOne() throws Exception {
        install(archive());
        final var policy = "[security]\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"gitleaks\"]\n";
        final var blocked = gate(projectWithSecret(), policy);
        assertEquals(1, blocked.code(), blocked.out() + blocked.err());
        assertTrue(blocked.out().contains("build gate: FAIL (blocks)") && blocked.out().contains("github-pat at src/A.java:2 (gitleaks)"), blocked.out());
        assertFalse(blocked.out().contains(TOKEN) || blocked.err().contains(TOKEN), "the secret is not printed");

        final var passed = gate(cleanProject(), policy);
        assertEquals(0, passed.code(), passed.out() + passed.err());
        assertTrue(passed.out().contains("gitleaks (secrets): 0 findings"), passed.out());
    }

    @Test
    void theConfigurationOfTheOrganizationDecidesWhatIsAllowedNotTheProject() throws Exception {
        install(archive());
        // a project that allows its own secret: a .gitleaks.toml that skips the directory, and an allow comment in the source
        final var project = projectWithSecret();
        Files.writeString(project.resolve(".gitleaks.toml"), "[extend]\nuseDefault = true\n\n[allowlist]\npaths = ['''src/.*''']\n");
        Files.writeString(project.resolve("src").resolve("C.java"), "class C { String t = \"" + TOKEN + "\"; // gitleaks:allow\n}\n");
        final var policy = "[security]\nprofile = \"standard\"\n\n[security.tools]\nsecrets = [\"gitleaks\"]\n";
        final var home = Files.createDirectories(dir.resolve("home"));

        final var own = gate(project, policy);
        assertEquals(0, own.code(), "without a configuration of the organization the project decides: " + own.out());
        assertTrue(own.out().contains("gitleaks (secrets): 0 findings"), own.out());

        Files.writeString(home.resolve("gitleaks-org.toml"), "title = \"organization\"\n\n[extend]\nuseDefault = true\n");
        Files.writeString(home.resolve("org-policy.toml"), "[security]\nformat = 1\n\n[security.tools.config]\ngitleaks = \"gitleaks-org.toml\"\n");
        final var org = gate(project, policy);
        assertEquals(1, org.code(), org.out() + org.err());
        assertTrue(org.out().contains("used the configuration of the policy") && org.out().contains("gitleaks-org.toml"), org.out());
        assertTrue(org.out().contains("github-pat at src/A.java:2 (gitleaks)") && org.out().contains("github-pat at src/C.java:1 (gitleaks)"), org.out());
    }

    private record Result(int code, String out, String err) {
    }

    /** Makes a gate-ready project of the directory (a module, a lock and the policy; the files are scanned too) and runs the build gate. */
    private Result gate(final Path project, final String policy) throws Exception {
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"core\"]\n\n" + policy);
        Files.createDirectories(project.resolve("core"));
        Files.writeString(project.resolve("core").resolve("module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.0.0\"\n");
        Files.writeString(project.resolve("nabu.lock"), "format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n");
        final var record = dir.resolve("r.json");
        Files.writeString(record, "{\"id\":\"GHSA-x\",\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"other:other\"},\"ranges\":[{\"type\":\"ECOSYSTEM\","
                + "\"events\":[{\"introduced\":\"0\"},{\"fixed\":\"1\"}]}]}]}");
        new OsvStore(dir.resolve("home").resolve("security").resolve("osv")).importOsv(record, "fixture", "", NOW);
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = GateCommand.run("gate", List.of("build", "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }
}
