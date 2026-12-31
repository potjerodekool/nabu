package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolsTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("windows");
    private static final String PLATFORM = Installer.currentPlatform();
    private static final String SARIF = "{\"version\":\"2.1.0\",\"runs\":[{\"tool\":{\"driver\":{\"name\":\"fake\",\"rules\":[{\"id\":\"R1\","
            + "\"shortDescription\":{\"text\":\"Hard coded key\"},\"properties\":{\"security-severity\":\"9.5\"}}]}},\"results\":["
            + "{\"ruleId\":\"R1\",\"message\":{\"text\":\"a key in the code\"},\"locations\":[{\"physicalLocation\":{\"artifactLocation\":{\"uri\":\"src/Main.java\"},\"region\":{\"startLine\":7}}}]},"
            + "{\"ruleId\":\"R2\",\"level\":\"note\",\"message\":{\"text\":\"minor\"},\"locations\":[{\"physicalLocation\":{\"artifactLocation\":{\"uri\":\"../../etc/passwd\"}}}]}]}]}";

    @TempDir
    Path dir;

    private final Map<String, byte[]> served = new HashMap<>();
    private int keyCount;

    private Fetcher fetcher() {
        return (uri, target, expected) -> {
            final var bytes = served.get(uri.toString());
            if (bytes == null) {
                throw new IOException("404 " + uri);
            }
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.write(target, bytes);
            return Signatures.sha256(target);
        };
    }

    /** A zip with a script as the tool: {@code --version} answers, anything else prints the SARIF file next to the script and exits with {@code exit}. */
    private byte[] fakeTool(final String sarif, final int exit, final String extra) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(WINDOWS ? "fake.cmd" : "fake"));
            final var script = WINDOWS
                    ? "@echo off\r\nif \"%1\"==\"--version\" (\r\n echo fake 1.0\r\n exit /b 0\r\n)\r\n" + extra + "type \"%~dp0result.sarif\"\r\nexit /b " + exit + "\r\n"
                    : "#!/bin/sh\nif [ \"$1\" = \"--version\" ]; then echo fake 1.0; exit 0; fi\n" + extra + "cat \"$(dirname \"$0\")/result.sarif\"\nexit " + exit + "\n";
            zip.write(script.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("result.sarif"));
            zip.write(sarif.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private String catalogText(final String trust, final String id, final String version, final byte[] artifact, final String extra) {
        return "format = 1\n\n[[tool]]\nid = \"" + id + "\"\nname = \"Fake scanner\"\ncategory = \"code\"\nlicense = \"MIT\"\ntrust = \"" + trust + "\"\n"
                + "command = [\"scan\", \"{input}\"]\nok-exit-codes = [0, 1]\ntimeout-seconds = 20\n" + extra
                + "\n[[tool.version]]\nversion = \"" + version + "\"\n\n[[tool.version.artifact]]\nplatform = \"" + PLATFORM + "\"\n"
                + "url = \"https://tools.example.org/" + id + "-" + version + ".zip\"\nsha256 = \"" + sha(artifact) + "\"\nsize = " + artifact.length + "\nkind = \"zip\"\n"
                + "executable = \"" + (WINDOWS ? "fake.cmd" : "fake") + "\"\n";
    }

    private static String sha(final byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path writeCatalog(final String text) throws IOException {
        final var file = dir.resolve("catalog.toml");
        Files.writeString(file, text);
        return file;
    }

    /** Signs the catalog with a new key and returns the public key. */
    private String signCatalog(final Path catalog) throws IOException {
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var name = "c" + (++keyCount);
        final var publicKey = KeyFiles.generate(keys.resolve(name + ".key"), keys.resolve(name + ".pub"), dir.resolve("project"));
        Signatures.sign(catalog, KeyFiles.loadPrivate(keys.resolve(name + ".key").toString(), dir.resolve("project"), Map.of()), NOW);
        return publicKey;
    }

    private record Out(int code, String out, String err) {
    }

    private Out command(final ToolRuntime runtime, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = ToolsCommand.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), Map.of(), fetcher(), runtime, PLATFORM, NOW);
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Out command(final String... args) {
        return command(new LocalProcessRuntime(), args);
    }

    private ToolStore store() {
        return new ToolStore(dir.resolve("home").resolve("tools"));
    }

    // the catalog

    @Test
    void anUnsignedCatalogMakesEveryToolUnverifiedAndASignedOneKeepsItsTrust() throws Exception {
        final var artifact = fakeTool(SARIF, 1, "");
        final var file = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var unsigned = Catalog.load(file, Set.of());
        assertFalse(unsigned.signed());
        assertEquals(Trust.UNVERIFIED, unsigned.find("fake").trust());
        assertEquals(Trust.OFFICIAL, unsigned.find("fake").declaredTrust());

        final var key = signCatalog(file);
        assertEquals(Trust.OFFICIAL, Catalog.load(file, Set.of(key)).find("fake").trust());
        // a valid signature of a key that is not trusted does not count
        assertEquals(Trust.UNVERIFIED, Catalog.load(file, Set.of("ed25519:AAAA")).find("fake").trust());
        // a catalog that was changed after it was signed does not count
        Files.writeString(file, Files.readString(file) + "\n# changed\n");
        assertEquals(Trust.UNVERIFIED, Catalog.load(file, Set.of(key)).find("fake").trust());
    }

    @Test
    void aCatalogIsReadStrictly() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var good = catalogText("verified", "fake", "1.0", artifact, "");
        assertNotNull(Catalog.load(writeCatalog(good), Set.of()));
        final var cases = Map.of(
                "unknown key", good.replace("license = \"MIT\"", "license = \"MIT\"\nscript = \"curl x | sh\""),
                "no hash", good.replace("sha256 = \"" + sha(artifact) + "\"", "sha256 = \"abc\""),
                "bad placeholder", good.replace("{input}", "{home}"),
                "executable outside", good.replace("executable = \"" + (WINDOWS ? "fake.cmd" : "fake") + "\"", "executable = \"../evil\""),
                "output file without placeholder", good.replace("trust = \"verified\"", "trust = \"verified\"\noutput = \"file\""),
                "bad trust", good.replace("verified", "trusted-by-me"),
                "format", good.replace("format = 1", "format = 2"),
                "no version", good.substring(0, good.indexOf("[[tool.version]]")));
        for (final var entry : cases.entrySet()) {
            final var file = writeCatalog(entry.getValue());
            assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()), entry.getKey());
        }
        final var twice = good + "\n" + good.substring(good.indexOf("[[tool]]"));
        assertThrows(ToolException.class, () -> Catalog.load(writeCatalog(twice), Set.of()));
    }

    // install

    @Test
    void aToolIsInstalledFromALocalCatalogWithAHashCheckAndRuns() throws Exception {
        final var artifact = fakeTool(SARIF, 1, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);

        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(0, install.code(), install.err() + install.out());
        assertTrue(install.out().contains("installed fake 1.0 (official, sha256 " + sha(artifact) + "), health check passed"), install.out());
        final var installed = store().find("fake");
        assertNotNull(installed);
        assertTrue(installed.healthChecked());
        assertTrue(Files.isRegularFile(store().executable(installed)));

        final var list = command("list", "--catalog", catalog.toString(), "--key", key);
        assertTrue(list.out().contains("signed by a trusted key") && list.out().contains("[installed 1.0]"), list.out());
        assertTrue(command("search", "scanner", "--catalog", catalog.toString(), "--key", key).out().contains("1 tool found"));

        final var run = command("run", "fake", "--project", dir.toString());
        assertEquals(0, run.code(), run.err() + run.out());
        assertTrue(run.out().contains("CRITICAL R1 src/Main.java:7 Hard coded key"), run.out());
        assertTrue(run.out().contains("LOW R2 etc/passwd minor"), run.out());
        assertTrue(run.out().contains("2 findings"), run.out());
    }

    @Test
    void aTamperedArtifactIsRefusedAndNothingStaysBehind() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var tampered = fakeTool(SARIF, 0, "echo tampered\r\n");
        served.put("https://tools.example.org/fake-1.0.zip", tampered);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);

        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(1, install.code());
        assertTrue(install.err().contains("the download has the hash " + sha(tampered) + ", the catalog says " + sha(artifact) + "; not installed"), install.err());
        assertNull(store().find("fake"));
        assertFalse(Files.exists(store().root().resolve("fake")), "no half install");
    }

    @Test
    void aToolThatIsNotVerifiedNeedsTheConsentOfTheUserForTheExactBytesAndIsNotStartedWithoutIsolation() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("unverified", "fake", "1.0", artifact, ""));

        final var refused = command("install", "fake", "--catalog", catalog.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("is not verified") && refused.err().contains("--accept-unverified " + sha(artifact)), refused.err());
        assertEquals(1, command("install", "fake", "--catalog", catalog.toString(), "--accept-unverified", "0".repeat(64)).code());

        final var accepted = command("install", "fake", "--catalog", catalog.toString(), "--accept-unverified", sha(artifact));
        assertEquals(0, accepted.code(), accepted.err());
        assertTrue(accepted.out().contains("health check NOT run"), accepted.out());
        assertFalse(store().find("fake").healthChecked());

        // the local runtime does not isolate, so a tool that is not verified is not run in it: the gate would be INCOMPLETE
        final var run = command("run", "fake", "--project", dir.toString());
        assertEquals(1, run.code());
        assertTrue(run.err().contains("INCOMPLETE: fake is not verified and the local process runtime does not isolate"), run.err());
    }

    @Test
    void theCheckStartsATrustedToolAndAToolThatIsNotVerifiedOnlyWhenAskedAfterComparingTheBytes() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("unverified", "fake", "1.0", artifact, ""));
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--accept-unverified", sha(artifact)).code());
        final var installed = store().find("fake");
        assertFalse(installed.healthChecked());
        assertNotNull(installed.executableSha256());
        assertFalse(installed.healthCheck().isEmpty());

        // not started without being asked: the bytes are compared and said
        final var not = command("check");
        assertEquals(0, not.code(), not.err());
        assertTrue(not.out().contains("NOT_STARTED") && not.out().contains("the executable is the installed one") && not.out().contains("--run-unisolated"), not.out());
        assertFalse(store().find("fake").healthChecked());

        // asked: it starts, and it is registered as health checked
        final var started = command("check", "fake", "--run-unisolated");
        assertEquals(0, started.code(), started.err());
        assertTrue(started.out().contains(": OK: ") && started.out().contains("started without isolation, as asked"), started.out());
        assertTrue(store().find("fake").healthChecked());

        // changed after the install: not started, said, and exit code 1; the gate does not run it either
        final var executable = store().executable(store().find("fake"));
        Files.writeString(executable, "#!/bin/sh\necho changed\n");
        final var changed = command("check", "fake", "--run-unisolated");
        assertEquals(1, changed.code());
        assertTrue(changed.err().contains("CHANGED") && changed.err().contains("has changed since it was installed"), changed.err());
        final var analysis = new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context());
        assertTrue(analysis.incomplete().get(0).contains("has changed since it was installed") && analysis.incomplete().get(0).contains("it was not run"), analysis.incomplete().toString());

        // gone
        Files.delete(executable);
        assertTrue(command("check", "fake").err().contains("is gone"));
        assertEquals(1, command("check", "other").code());
        assertEquals(2, command("check", "a", "b").code());
        assertEquals(2, command("list", "--run-unisolated").code());
    }

    @Test
    void theCheckOfATrustedToolStartsItAndAToolThatDoesNotStartFails() throws Exception {
        installedFake(SARIF, 0, "", "");
        final var ok = command("check");
        assertEquals(0, ok.code(), ok.err());
        assertTrue(ok.out().contains("fake 1.0 (official): OK: ") && !ok.out().contains("without isolation"), ok.out());

        // a registry from before the hashes were recorded: said, and the tool still starts
        final var old = store().find("fake");
        store().register(new ToolStore.Installed(old.id(), old.version(), old.platform(), old.sha256(), old.trust(), old.installedAt(), old.executable(), true,
                old.name(), old.category(), old.outputFile(), old.network(), old.offline(), old.command(), old.configArgs(), old.okExitCodes(), old.timeoutSeconds(), old.env()));
        final var unknown = command("check", "fake");
        assertEquals(1, unknown.code());
        assertTrue(unknown.err().contains("its health check is not recorded"), unknown.err());
    }

    @Test
    void aToolThatDoesNotStartIsNotInstalled() throws Exception {
        // exits with 3 on --version
        final var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(WINDOWS ? "fake.cmd" : "fake"));
            zip.write((WINDOWS ? "@echo off\r\nexit /b 3\r\n" : "#!/bin/sh\nexit 3\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        final var artifact = out.toByteArray();
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(1, install.code());
        assertTrue(install.err().contains("does not start (exit code 3)"), install.err());
        assertNull(store().find("fake"));
    }

    @Test
    void anArchiveCannotWriteOutsideTheInstallDirectory() throws Exception {
        final var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("../../escaped.txt"));
            zip.write("x".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        final var artifact = out.toByteArray();
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(1, install.code());
        assertTrue(install.err().contains("outside the install directory"), install.err());
        assertFalse(Files.exists(dir.resolve("home").resolve("escaped.txt")));
    }

    @Test
    void onlyHttpsSourcesAreAllowed() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, "").replace("https://tools.example.org", "http://tools.example.org"));
        final var key = signCatalog(catalog);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(1, install.code());
        assertTrue(install.err().contains("is not an allowed source"), install.err());
    }

    @Test
    void updateInstallsTheNewerVersionAndUninstallRemovesTheTool() throws Exception {
        final var v1 = fakeTool(SARIF, 0, "");
        final var v2 = fakeTool(SARIF, 1, "");
        served.put("https://tools.example.org/fake-1.0.zip", v1);
        served.put("https://tools.example.org/fake-1.10.zip", v2);
        final var first = writeCatalog(catalogText("official", "fake", "1.0", v1, ""));
        final var key = signCatalog(first);
        assertEquals(0, command("install", "fake", "--catalog", first.toString(), "--key", key).code());
        assertEquals("1.0", store().find("fake").version());

        final var second = dir.resolve("catalog2.toml");
        final var text = catalogText("official", "fake", "1.0", v1, "") + "\n[[tool.version]]\nversion = \"1.10\"\n\n[[tool.version.artifact]]\nplatform = \"" + PLATFORM
                + "\"\nurl = \"https://tools.example.org/fake-1.10.zip\"\nsha256 = \"" + sha(v2) + "\"\nkind = \"zip\"\nexecutable = \"" + (WINDOWS ? "fake.cmd" : "fake") + "\"\n";
        Files.writeString(second, text);
        final var key2 = signCatalog(second);
        final var update = command("update", "--catalog", second.toString(), "--key", key2);
        assertEquals(0, update.code(), update.err());
        assertTrue(update.out().contains("updated fake 1.0 -> 1.10"), update.out());
        assertEquals("1.10", store().find("fake").version(), "1.10 is higher than 1.0 and not lower than 1.9");
        final var audit = Files.readAllLines(new io.github.potjerodekool.nabu.security.audit.AuditLog(dir.resolve("home")).file());
        assertEquals(2, audit.size(), audit.toString());
        assertTrue(audit.get(0).contains("\"tool-install\"") && audit.get(1).contains("\"tool-update\""), audit.toString());
        assertTrue(command("update", "--catalog", second.toString(), "--key", key2).out().contains("fake 1.10 is the latest"));

        assertEquals(0, command("uninstall", "fake").code());
        assertNull(store().find("fake"));
        assertFalse(Files.exists(store().root().resolve("fake")));
        assertEquals(1, command("uninstall", "fake").code());
    }

    // running

    private ToolAnalysis installedFake(final String sarif, final int exit, final String extra, final String catalogExtra) throws Exception {
        final var artifact = fakeTool(sarif, exit, extra);
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, catalogExtra));
        final var key = signCatalog(catalog);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(0, install.code(), install.err());
        return new ToolAnalysis("fake", store(), new LocalProcessRuntime());
    }

    private AnalysisContext context() {
        return new AnalysisContext(dir, GatePhase.DEVELOPMENT, false);
    }

    // the {files} placeholder

    private ToolAnalysis installedWithFiles(final String fileTypes, final ToolRuntime runtime) throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var text = catalogText("official", "fake", "1.0", artifact, "file-types = " + fileTypes + "\n").replace("command = [\"scan\", \"{input}\"]", "command = [\"lint\", \"--json\", \"{files}\"]");
        final var catalog = writeCatalog(text);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog));
        assertEquals(0, install.code(), install.err());
        return new ToolAnalysis("fake", store(), runtime);
    }

    private static class Recording implements ToolRuntime {
        final java.util.List<java.util.List<String>> runs = new java.util.ArrayList<>();

        @Override
        public String name() {
            return "recording";
        }

        @Override
        public boolean isolates() {
            return false;
        }

        @Override
        public RunResult run(final RunRequest request) {
            runs.add(request.arguments());
            return new RunResult(0, SARIF, "", false, false);
        }
    }

    @Test
    void theFilesPlaceholderBecomesTheFilesOfTheProjectThatMatchAndNothingIsStartedWithoutThem() throws Exception {
        final var runtime = new Recording();
        final var analysis = installedWithFiles("[\"Dockerfile\", \"Dockerfile.*\", \"*.dockerfile\"]", runtime);
        assertEquals(java.util.List.of("lint", "--json", "{files}").size(), store().find("fake").command().size());
        assertEquals(java.util.List.of("Dockerfile", "Dockerfile.*", "*.dockerfile"), store().find("fake").fileTypes(), "the patterns are kept in the registry");

        final var empty = analysis.analyze(context());
        assertTrue(empty.isComplete() && empty.findings().isEmpty(), "no file of that kind: nothing to find");
        assertTrue(runtime.runs.isEmpty(), "and the tool is not started");

        Files.createDirectories(dir.resolve("app"));
        Files.writeString(dir.resolve("Dockerfile"), "FROM x\n");
        Files.writeString(dir.resolve("app").resolve("Dockerfile.dev"), "FROM x\n");
        Files.writeString(dir.resolve("app").resolve("web.dockerfile"), "FROM x\n");
        Files.writeString(dir.resolve("app").resolve("Dockerfile-not"), "no\n");
        Files.writeString(dir.resolve("README.md"), "no\n");
        final var result = analysis.analyze(context());
        assertTrue(result.isComplete(), result.incomplete().toString());
        assertEquals(1, runtime.runs.size());
        final var arguments = runtime.runs.get(0);
        assertEquals("lint", arguments.get(0));
        assertEquals("--json", arguments.get(1));
        assertEquals(java.util.List.of(dir.resolve("Dockerfile"), dir.resolve("app").resolve("Dockerfile.dev"), dir.resolve("app").resolve("web.dockerfile")).stream()
                .map(p -> p.toAbsolutePath().normalize()).sorted().map(Path::toString).toList(), arguments.subList(2, arguments.size()), "in the order of the paths, the same every time");
    }

    @Test
    void theFilesPlaceholderNeverFollowsALinkSkipsDotGitAndTooManyFilesMakeTheRunIncomplete() throws Exception {
        final var patterns = java.util.List.of("Dockerfile");
        Files.createDirectories(dir.resolve("p").resolve(".git"));
        Files.writeString(dir.resolve("p").resolve(".git").resolve("Dockerfile"), "x");
        Files.writeString(dir.resolve("p").resolve("Dockerfile"), "x");
        Files.createDirectories(dir.resolve("outside"));
        Files.writeString(dir.resolve("outside").resolve("Dockerfile"), "x");
        try {
            Files.createSymbolicLink(dir.resolve("p").resolve("linked"), dir.resolve("outside"));
            Files.createSymbolicLink(dir.resolve("p").resolve("sub.dockerfile"), dir.resolve("outside").resolve("Dockerfile"));
            org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(dir.resolve("p").resolve("Dockerfile").toAbsolutePath().normalize()),
                    ProjectFiles.find(dir.resolve("p"), java.util.List.of("Dockerfile", "*.dockerfile"), "fake"), "a link to a directory or a file is not followed; .git is not searched");
        } catch (final UnsupportedOperationException | java.io.IOException e) {
            org.junit.jupiter.api.Assumptions.abort("no symbolic links here: " + e);
        }
        Files.createDirectories(dir.resolve("many"));
        for (int i = 0; i <= ProjectFiles.MAX_FILES; i++) {
            final var d = Files.createDirectories(dir.resolve("many").resolve("d" + i));
            Files.writeString(d.resolve("Dockerfile"), "x");
        }
        assertTrue(assertThrows(ToolException.class, () -> ProjectFiles.find(dir.resolve("many"), patterns, "fake")).getMessage().contains("more than " + ProjectFiles.MAX_FILES));
    }

    @Test
    void theFilesPlaceholderIsOnlyAllowedAsAWholeArgumentOnceAndWithPatternsOfFileNames() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var base = catalogText("official", "fake", "1.0", artifact, "");
        final java.util.function.BiConsumer<String, String> rejects = (text, message) -> {
            try {
                final var file = writeCatalog(text);
                final var e = assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()));
                assertTrue(e.getMessage().contains(message), e.getMessage());
            } catch (final IOException e) {
                throw new IllegalStateException(e);
            }
        };
        rejects.accept(base.replace("{input}", "{files}"), "file-types");
        rejects.accept(base.replace("{input}", "x{files}"), "only placeholders");
        rejects.accept(base.replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{files}\", \"{files}\"]").replace("timeout", "file-types = [\"Dockerfile\"]\ntimeout"), "more than once");
        for (final var bad : java.util.List.of("\"*\"", "\"**\"", "\"../Dockerfile\"", "\"a/b\"", "\"\"")) {
            rejects.accept(base.replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{files}\"]").replace("timeout", "file-types = [" + bad + "]\ntimeout"), "file-types");
        }
        final var ok = writeCatalog(base.replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{files}\"]").replace("timeout", "file-types = [\"Dockerfile\", \"*.dockerfile\"]\ntimeout"));
        assertEquals(java.util.List.of("Dockerfile", "*.dockerfile"), Catalog.load(ok, Set.of()).find("fake").fileTypes());
    }

    private ToolAnalysis installedWithArtifacts(final ToolRuntime runtime, final Path repository) throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var text = catalogText("official", "fake", "1.0", artifact, "").replace("command = [\"scan\", \"{input}\"]", "command = [\"scan\", \"--json\", \"{artifacts}\"]");
        final var catalog = writeCatalog(text);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog));
        assertEquals(0, install.code(), install.err());
        return new ToolAnalysis("fake", store(), runtime, null, repository);
    }

    private Path jar(final Path repository, final String group, final String artifact, final String version, final String content) throws IOException {
        final var directory = Files.createDirectories(repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version));
        final var file = directory.resolve(artifact + "-" + version + ".jar");
        Files.writeString(file, content);
        return file;
    }

    @Test
    void theToolsOfTheCatalogThatReportNoFindingsAreReadAndAScannerAmongThemIsNot() throws Exception {
        final var catalog = Catalog.load(java.nio.file.Path.of("..", "security-catalog", "catalog.toml"), Set.of());
        for (final var id : java.util.List.of("syft", "cosign")) {
            assertEquals(OutputFormats.NONE, catalog.find(id).outputFormat(), id);
            assertTrue(catalog.find(id).command().isEmpty(), id);
        }
        assertEquals("sarif", catalog.find("checkov").outputFormat());
        final var file = writeCatalog(catalogText("official", "fake", "1.0", new byte[] {1}, "output-format = \"none\""));
        assertTrue(assertThrows(ToolException.class, () -> Catalog.load(file, Set.of())).getMessage().contains("command is empty"));
    }

    private void lock(final String... artifacts) throws IOException {
        final var text = new StringBuilder("format 1\n\nmodule com.example.core\ndeclared " + "a".repeat(64) + "\n");
        for (final var a : artifacts) {
            text.append("artifact ").append(a).append('\n');
        }
        Files.writeString(dir.resolve("nabu.lock"), text.toString());
    }

    @Test
    void theArtifactsPlaceholderBecomesTheFilesOfTheLockAndNothingIsStartedWithoutThem() throws Exception {
        final var repository = dir.resolve("repo");
        final var runtime = new Recording();
        final var analysis = installedWithArtifacts(runtime, repository);

        final var none = analysis.analyze(context());
        assertTrue(none.isComplete() && none.findings().isEmpty() && runtime.runs.isEmpty(), "no nabu.lock: nothing to look at, and the tool is not started");

        final var b = jar(repository, "org.b", "b", "2.0", "bbb");
        final var a = jar(repository, "com.a", "a", "1.0", "aaa");
        lock("org.b:b:2.0 compile " + sha("bbb".getBytes(StandardCharsets.UTF_8)), "com.a:a:1.0 runtime " + sha("aaa".getBytes(StandardCharsets.UTF_8)),
                "org.b:b:2.0 test " + sha("bbb".getBytes(StandardCharsets.UTF_8)));
        final var result = analysis.analyze(context());
        assertTrue(result.isComplete(), result.incomplete().toString());
        assertEquals(1, runtime.runs.size());
        assertEquals(List.of("scan", "--json", a.toAbsolutePath().normalize().toString(), b.toAbsolutePath().normalize().toString()).stream().sorted().toList().size(), runtime.runs.get(0).size());
        assertEquals(List.of(a, b).stream().map(p -> p.toAbsolutePath().normalize()).sorted().map(Path::toString).toList(), runtime.runs.get(0).subList(2, 4), "sorted, each file once, every scope");
    }

    @Test
    void aFileOfTheLockThatIsMissingOrNotTheSameMakesTheRunIncompleteAndNothingIsStarted() throws Exception {
        final var repository = dir.resolve("repo");
        final var runtime = new Recording();
        final var analysis = installedWithArtifacts(runtime, repository);
        jar(repository, "com.a", "a", "1.0", "aaa");
        lock("com.a:a:1.0 compile " + sha("aaa".getBytes(StandardCharsets.UTF_8)), "org.b:b:2.0 compile " + "1".repeat(64));
        final var missing = analysis.analyze(context());
        assertFalse(missing.isComplete());
        assertTrue(missing.incomplete().toString().contains("org.b:b:2.0 is not in"), missing.incomplete().toString());

        lock("com.a:a:1.0 compile " + "2".repeat(64));
        final var changed = analysis.analyze(context());
        assertFalse(changed.isComplete());
        assertTrue(changed.incomplete().toString().contains("is not the file of nabu.lock"), changed.incomplete().toString());
        assertTrue(runtime.runs.isEmpty(), "a tool that would look at fewer or other files than the lock has is not started");
    }

    @Test
    void theArtifactsPlaceholderIsOnlyAllowedAsAWholeArgumentOnceAndNotWithFiles() throws Exception {
        final var base = catalogText("official", "fake", "1.0", fakeTool(SARIF, 0, ""), "");
        final java.util.function.BiConsumer<String, String> rejects = (text, message) -> {
            try {
                final var file = writeCatalog(text);
                final var e = assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()));
                assertTrue(e.getMessage().contains(message), e.getMessage());
            } catch (final IOException e) {
                throw new IllegalStateException(e);
            }
        };
        rejects.accept(base.replace("{input}", "x{artifacts}"), "only placeholders");
        rejects.accept(base.replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{artifacts}\", \"{artifacts}\"]"), "more than once");
        rejects.accept(base.replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{artifacts}\", \"{files}\"]").replace("timeout", "file-types = [\"Dockerfile\"]\ntimeout"), "{files} and {artifacts}");
        Catalog.load(writeCatalog(base.replace("{input}", "{artifacts}")), Set.of());
    }

    @Test
    void theArtifactsPlaceholderCanPutAFlagBeforeEveryFileForAToolThatTakesOnePerOption() throws Exception {
        final var repository = dir.resolve("repo");
        final var runtime = new Recording();
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, "").replace("[\"scan\", \"{input}\"]", "[\"scan\", \"{artifacts:--scan}\"]"));
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog)).code());
        final var a = jar(repository, "com.a", "a", "1.0", "aaa");
        final var b = jar(repository, "org.b", "b", "2.0", "bbb");
        lock("com.a:a:1.0 compile " + sha("aaa".getBytes(StandardCharsets.UTF_8)), "org.b:b:2.0 compile " + sha("bbb".getBytes(StandardCharsets.UTF_8)));
        assertTrue(new ToolAnalysis("fake", store(), runtime, null, repository).analyze(context()).isComplete());
        assertEquals(List.of("scan", "--scan", a.toAbsolutePath().normalize().toString(), "--scan", b.toAbsolutePath().normalize().toString()), runtime.runs.get(0));
        for (final var bad : List.of("{artifacts:scan}", "{artifacts:--sc an}", "{artifacts:}", "x{artifacts:--scan}")) {
            final var text = catalogText("official", "fake", "1.0", artifact, "").replace("[\"scan\", \"{input}\"]", "[\"scan\", \"" + bad + "\"]");
            final var file = writeCatalog(text);
            assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()), bad);
        }
    }

    @Test
    void theArtifactsDirectoryPlaceholderIsOneArgumentWithCopiesThatAreRemovedAfterTheRun() throws Exception {
        final var repository = dir.resolve("repo");
        final var seen = new java.util.ArrayList<String>();
        final var directories = new java.util.ArrayList<Path>();
        final ToolRuntime runtime = new Recording() {
            @Override
            public RunResult run(final RunRequest request) {
                final var directory = Path.of(request.arguments().get(2));
                directories.add(directory);
                assertFalse(directory.startsWith(request.writableDirectory()), "the tool may write to its output, not to the jars it reads");
                try (var files = Files.walk(directory)) {
                    files.filter(Files::isRegularFile).map(f -> directory.relativize(f).toString().replace('\\', '/')).sorted().forEach(seen::add);
                } catch (final IOException e) {
                    throw new IllegalStateException(e);
                }
                return super.run(request);
            }
        };
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, "").replace("[\"scan\", \"{input}\"]", "[\"scan\", \"--scan\", \"{artifacts-dir}\"]"));
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog)).code());
        jar(repository, "com.a", "a", "1.0", "aaa");
        jar(repository, "org.b", "b", "2.0", "bbb");
        jar(repository, "org.c", "not-in-the-lock", "1.0", "ccc");
        lock("com.a:a:1.0 compile " + sha("aaa".getBytes(StandardCharsets.UTF_8)), "org.b:b:2.0 compile " + sha("bbb".getBytes(StandardCharsets.UTF_8)));

        final var result = new ToolAnalysis("fake", store(), runtime, null, repository).analyze(context());

        assertTrue(result.isComplete(), result.incomplete().toString());
        assertEquals(List.of("com/a/a/1.0/a-1.0.jar", "org/b/b/2.0/b-2.0.jar"), seen, "the files of the lock and no others, as in the repository");
        assertFalse(Files.exists(directories.get(0)), "removed after the run");
    }

    @Test
    void theLocationOfAJarIsRelativeToTheLocalRepositoryAndAFileOfTheProjectStaysRelativeToTheProject() throws Exception {
        final var repository = dir.resolve("repo");
        final var project = dir.resolve("project");
        final var roots = List.of(project, repository);
        final var jar = repository.resolve("commons-io").resolve("commons-io").resolve("2.6").resolve("commons-io-2.6.jar");
        assertEquals("commons-io/commons-io/2.6/commons-io-2.6.jar", SarifAdapter.relative("file://" + jar, roots), "the form of Dependency-Check: file://C:\\...");
        assertEquals("commons-io/commons-io/2.6/commons-io-2.6.jar", SarifAdapter.relative(jar.toString().replace('\\', '/'), roots));
        assertEquals("core/pom.xml", SarifAdapter.relative(project.resolve("core").resolve("pom.xml").toString(), roots), "the project comes first");
        assertEquals("elsewhere/x.jar".replace("elsewhere/", dir.getRoot().relativize(dir).toString().replace('\\', '/') + "/other/"),
                SarifAdapter.relative(dir.resolve("other").resolve("x.jar").toString(), roots), "outside both: as before, without the root");
    }

    @Test
    void aMainArtifactForAnyPlatformIsAllowedForAnArchiveNotForOneFileAndNotNextToAPlatform() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var base = catalogText("official", "fake", "1.0", artifact, "");
        final var any = base.replace("platform = \"" + PLATFORM + "\"", "platform = \"any\"");
        final var catalog = Catalog.load(writeCatalog(any), Set.of());
        assertNotNull(catalog.find("fake").version("1.0").forPlatform("linux-x86_64"));
        assertNotNull(catalog.find("fake").version("1.0").forPlatform("windows-x86_64"));
        assertEquals(List.of("1.0"), catalog.find("fake").versionsFor("macos-aarch64"));

        assertTrue(assertThrows(ToolException.class, () -> Catalog.load(writeCatalog(any.replace("kind = \"zip\"", "kind = \"file\"")), Set.of())).getMessage().contains("platform any"));
        final var both = base + "\n[[tool.version.artifact]]\nplatform = \"any\"\nurl = \"https://tools.example.org/other.zip\"\nsha256 = \"" + "3".repeat(64) + "\"\nsize = 1\nkind = \"zip\"\nexecutable = \"x\"\n";
        assertTrue(assertThrows(ToolException.class, () -> Catalog.load(writeCatalog(both), Set.of())).getMessage().contains("any platform"));

        final var tool = installedAny(artifact, any);
        assertEquals("any", store().find("fake").platform().equals(PLATFORM) ? "any" : "other", "it is installed under the platform of the machine");
        assertTrue(tool.analyze(context()).isComplete());
    }

    private ToolAnalysis installedAny(final byte[] artifact, final String text) throws Exception {
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(text);
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog));
        assertEquals(0, install.code(), install.err());
        return new ToolAnalysis("fake", store(), new LocalProcessRuntime());
    }

    private static final String DATA_CATALOG = "data-dir = true\ndata-update = [\"--refresh\", \"{data}\", \"{key}\"]\ndata-update-key-env = \"FAKE_KEY\"\ndata-max-age-days = 3\n";

    private static final class Scripted implements ToolRuntime {
        final java.util.List<java.util.List<String>> runs = new java.util.ArrayList<>();
        final java.util.List<ToolRuntime.RunRequest> requests = new java.util.ArrayList<>();
        int exit = 0;
        String stderr = "";

        @Override
        public String name() {
            return "scripted";
        }

        @Override
        public boolean isolates() {
            return false;
        }

        @Override
        public RunResult run(final RunRequest request) {
            runs.add(request.arguments());
            requests.add(request);
            return new RunResult(exit, SARIF, stderr, false, false);
        }
    }

    private Out commandWith(final ToolRuntime runtime, final Map<String, String> environment, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = ToolsCommand.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), environment, fetcher(), runtime, PLATFORM, NOW);
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private void installWithData(final String trust) throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var text = catalogText(trust, "fake", "1.0", artifact, DATA_CATALOG).replace("command = [\"scan\", \"{input}\"]", "command = [\"scan\", \"--data\", \"{data}\"]");
        final var catalog = writeCatalog(text);
        final var install = trust.equals("official") ? command("install", "fake", "--catalog", catalog.toString(), "--key", signCatalog(catalog))
                : command("install", "fake", "--catalog", catalog.toString(), "--accept-unverified", sha(artifact));
        assertEquals(0, install.code(), install.err());
    }

    @Test
    void theDataOfAToolIsNotInItsInstallationAndARunWithoutOrWithOldDataIsIncomplete() throws Exception {
        installWithData("official");
        final var runtime = new Scripted();
        final var analysis = new ToolAnalysis("fake", store(), runtime);
        final var data = store().dataDirectory("fake");
        assertFalse(data.startsWith(store().directory("fake", "1.0", PLATFORM)), "the data is not in the installation, so it is not in its hash");

        final var none = analysis.analyze(context());
        assertFalse(none.isComplete());
        assertTrue(none.incomplete().toString().contains("no data yet (nabu security tools update-data fake)"), none.incomplete().toString());

        Files.createDirectories(data);
        Files.writeString(data.resolveSibling("fake.updated"), NOW.minus(java.time.Duration.ofDays(10)).toString());
        final var old = analysis.analyze(context());
        assertFalse(old.isComplete());
        assertTrue(old.incomplete().toString().contains("days old, more than 3"), old.incomplete().toString());
        assertTrue(runtime.runs.isEmpty(), "a tool on missing or old data is not started");

        Files.writeString(data.resolveSibling("fake.updated"), java.time.Instant.now().toString());
        final var fresh = analysis.analyze(context());
        assertTrue(fresh.isComplete(), fresh.incomplete().toString());
        assertEquals(List.of("scan", "--data", data.toString()), runtime.runs.get(0), "{data} is the directory of the data");
        assertFalse(runtime.requests.get(0).network(), "a run has no network, only the update does");
    }

    @Test
    void updateDataNeedsTheKeyFromTheNamedVariableGivesItOnlyToTheProgramAndNeverShowsIt() throws Exception {
        installWithData("official");
        final var runtime = new Scripted();
        final var secret = "s3cr3t-key-value";

        final var missing = commandWith(runtime, Map.of(), "update-data", "fake");
        assertEquals(1, missing.code());
        assertTrue(missing.err().contains("FAKE_KEY") && !missing.err().contains(secret), missing.err());
        assertTrue(runtime.runs.isEmpty());

        runtime.exit = 3;
        runtime.stderr = "request failed for key " + secret + "\n";
        final var failed = commandWith(runtime, Map.of("FAKE_KEY", secret), "update-data", "fake");
        assertEquals(1, failed.code());
        assertFalse((failed.out() + failed.err()).contains(secret), "the key is not in what is shown: " + failed.err());
        assertTrue(failed.err().contains("***") && failed.err().contains("not marked as new"), failed.err());
        assertNull(store().dataUpdated("fake"), "a failed update does not make the data new");

        runtime.exit = 0;
        runtime.stderr = "";
        final var ok = commandWith(runtime, Map.of("FAKE_KEY", secret), "update-data", "fake");
        assertEquals(0, ok.code(), ok.err());
        assertFalse((ok.out() + ok.err()).contains(secret));
        final var request = runtime.requests.get(runtime.requests.size() - 1);
        assertEquals(List.of("--refresh", store().dataDirectory("fake").toString(), secret), request.arguments());
        assertTrue(request.network(), "the update is the step that has the network");
        assertEquals(store().dataDirectory("fake"), request.writableDirectory(), "and the only one that writes the data");
        assertNotNull(store().dataUpdated("fake"));
        assertFalse(Files.readString(dir.resolve("home").resolve("tools").resolve("installed.json")).contains(secret), "the registry has the name of the variable, never the value");
        assertTrue(Files.readString(dir.resolve("home").resolve("tools").resolve("installed.json")).contains("FAKE_KEY"));
    }

    @Test
    void theKeyOfAnUpdateCanBeNamedByTheDeveloperOrTheOrganizationAndNeverByTheProject() throws Exception {
        installWithData("official");
        final var runtime = new Scripted();
        final var environment = Map.of("FAKE_KEY", "from-the-variable", "OF_THE_PROJECT", "other-secret", "OF_THE_DEVELOPER", "named-by-the-developer");
        final var project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("project.toml"), "[security]\ncredentials.FAKE_KEY = \"env:OF_THE_PROJECT\"\n");

        final var ignored = commandWith(runtime, environment, "update-data", "fake", "--project", project.toString());
        assertEquals(0, ignored.code(), ignored.err());
        assertTrue(ignored.err().contains("of project.toml is not used"), ignored.err());
        assertEquals("from-the-variable", runtime.requests.get(0).arguments().get(2));

        Files.writeString(dir.resolve("home").resolve("security.toml"), "[security]\nformat = 1\ncredentials.FAKE_KEY = \"env:OF_THE_DEVELOPER\"\n");
        final var named = commandWith(runtime, environment, "update-data", "fake", "--project", project.toString());
        assertEquals(0, named.code(), named.err());
        assertEquals("named-by-the-developer", runtime.requests.get(1).arguments().get(2));
        assertFalse((named.out() + named.err()).contains("named-by-the-developer"));

        final var unset = commandWith(runtime, Map.of("FAKE_KEY", "from-the-variable"), "update-data", "fake", "--project", project.toString());
        assertEquals(1, unset.code(), "a reference that names nothing is not replaced by the variable");
        assertEquals(2, runtime.requests.size());
    }

    @Test
    void aBuildWithoutAPolicyIsToldAboutAnInstalledToolThatIsNotThePinnedOne() throws Exception {
        installWithData("official");
        final var project = Files.createDirectories(dir.resolve("project"));
        final var platform = Installer.currentPlatform();
        assertEquals(List.of(), io.github.potjerodekool.nabu.security.gate.BuildGate.pinWarnings(project, dir.resolve("home")));

        ToolPins.empty().with(new ToolPins.Pin("fake", "9.9", platform, "0".repeat(64))).with(new ToolPins.Pin("absent", "1.0", platform, "0".repeat(64))).write(project);
        final var warnings = io.github.potjerodekool.nabu.security.gate.BuildGate.pinWarnings(project, dir.resolve("home"));
        assertEquals(1, warnings.size(), "nothing about a tool that is not installed: " + warnings);
        assertTrue(warnings.get(0).contains("fake 1.0 is installed, but nabu.tools.lock pins 9.9"), warnings.get(0));
    }

    @Test
    void aToolThatIsNotVerifiedGetsNoUpdateAndNoKeyAndOneWithoutDataIsRefused() throws Exception {
        installWithData("unverified");
        final var runtime = new Scripted();
        final var refused = commandWith(runtime, Map.of("FAKE_KEY", "x"), "update-data", "fake");
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("not verified"), refused.err());
        assertTrue(runtime.runs.isEmpty(), "no key and no network for a tool that is not verified");

        final var plain = installedFake(SARIF, 0, "", "");
        assertNotNull(plain);
        final var none = commandWith(runtime, Map.of(), "update-data", "fake");
        assertEquals(1, none.code());
        assertTrue(none.err().contains("keeps no data"), none.err());
    }

    @Test
    void theDataKeysOfACatalogAreStrict() throws Exception {
        final var base = catalogText("official", "fake", "1.0", fakeTool(SARIF, 0, ""), "");
        final java.util.function.BiConsumer<String, String> rejects = (text, message) -> {
            try {
                final var file = writeCatalog(text);
                final var e = assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()));
                assertTrue(e.getMessage().contains(message), e.getMessage());
            } catch (final IOException e) {
                throw new IllegalStateException(e);
            }
        };
        final var withData = base.replace("{input}", "{data}").replace("timeout-seconds = 20", "timeout-seconds = 20\n" + DATA_CATALOG);
        final var catalog = Catalog.load(writeCatalog(withData), Set.of());
        final var data = catalog.find("fake").data();
        assertEquals(List.of("--refresh", "{data}", "{key}"), data.update());
        assertEquals("FAKE_KEY", data.keyEnv());
        assertEquals(3, data.maxAgeDays());

        rejects.accept(base.replace("{input}", "{data}"), "without data-dir");
        rejects.accept(base.replace("timeout-seconds = 20", "timeout-seconds = 20\n" + DATA_CATALOG), "has {data} (once");
        rejects.accept(withData.replace("data-update = [\"--refresh\", \"{data}\", \"{key}\"]\n", ""), "data-update");
        rejects.accept(withData.replace("data-update-key-env = \"FAKE_KEY\"\n", ""), "{key} once if and only if");
        rejects.accept(withData.replace("\"{key}\"", "\"x{key}\""), "only placeholders");
        rejects.accept(withData.replace("FAKE_KEY", "fake key"), "name of an environment variable");
        rejects.accept(withData.replace("data-max-age-days = 3", "data-max-age-days = 0"), "1 to 3650");
        rejects.accept(withData.replace("[\"--refresh\", \"{data}\", \"{key}\"]", "[\"--refresh\", \"{key}\"]"), "{data} 0 times");
    }

    @Test
    void theSarifOfAToolBecomesFindingsWithTheOriginalKept() throws Exception {
        final var result = installedFake(SARIF, 1, "", "").analyze(context());
        assertTrue(result.isComplete(), result.incomplete().toString());
        assertEquals(2, result.findings().size());
        final var first = result.findings().get(0);
        assertEquals("R1", first.ruleId());
        assertEquals(Severity.CRITICAL, first.severity());
        assertEquals(FindingCategory.CODE, first.category());
        assertEquals("fake", first.sourceTool());
        assertEquals("src/Main.java", first.location().path());
        assertEquals(7, first.location().line());
        assertTrue(first.originalResult().contains("a key in the code"));
        assertEquals(Severity.LOW, result.findings().get(1).severity());
        assertEquals("etc/passwd", result.findings().get(1).location().path(), "a path outside the project is cut to the part inside");
        assertEquals(64, first.fingerprint().length());
    }

    private static final String NABU_FINDINGS = "{\"format\":\"nabu-findings/1\",\"findings\":["
            + "{\"ruleId\":\"X-1\",\"severity\":\"critical\",\"message\":\"bad thing\\nmore\",\"path\":\"/abs/elsewhere/../src/A.java\",\"line\":12,\"confidence\":\"HIGH\"},"
            + "{\"ruleId\":\"X-2\",\"severity\":\"LOW\",\"message\":\"minor\",\"title\":\"Minor\"}]}";

    @Test
    void theOutputFormatOfTheCatalogDecidesWhichAdapterReadsIt() throws Exception {
        final var found = installedFake(NABU_FINDINGS, 0, "", "output-format = \"nabu-findings\"\n").analyze(context());
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(2, found.findings().size());
        final var first = found.findings().get(0);
        assertEquals("X-1", first.ruleId());
        assertEquals(Severity.CRITICAL, first.severity());
        assertEquals(io.github.potjerodekool.nabu.security.Confidence.HIGH, first.confidence());
        assertEquals("bad thing", first.title());
        assertEquals("abs/src/A.java", first.location().path(), "an absolute path is made relative, and .. cannot leave the project");
        assertEquals(12, first.location().line());
        assertEquals("Minor", found.findings().get(1).title());
        assertNull(found.findings().get(1).location());
        assertEquals("nabu-findings", store().find("fake").outputFormat());
        installedFake(SARIF, 0, "", "");
        assertEquals("sarif", store().find("fake").outputFormat());
    }

    @Test
    void theNabuFindingsFormatHasNoDefaultsToHideBehind() throws Exception {
        final var root = dir;
        for (final var bad : List.of(
                "{\"findings\":[]}",
                "{\"format\":\"nabu-findings/2\",\"findings\":[]}",
                "{\"format\":\"nabu-findings/1\"}",
                "{\"format\":\"nabu-findings/1\",\"findings\":[1]}",
                "{\"format\":\"nabu-findings/1\",\"findings\":[{\"ruleId\":\"a\",\"message\":\"m\"}]}",
                "{\"format\":\"nabu-findings/1\",\"findings\":[{\"ruleId\":\"a\",\"message\":\"m\",\"severity\":\"SCARY\"}]}",
                "{\"format\":\"nabu-findings/1\",\"findings\":[{\"severity\":\"LOW\",\"message\":\"m\"}]}",
                "{\"format\":\"nabu-findings/1\",\"findings\":[{\"ruleId\":\"a\",\"message\":\"m\",\"severity\":\"LOW\",\"confidence\":\"SURE\"}]}")) {
            assertThrows(ToolException.class, () -> NabuFindingsAdapter.parse(bad, "t", FindingCategory.CODE, root), bad);
        }
        assertEquals(0, NabuFindingsAdapter.parse("{\"format\":\"nabu-findings/1\",\"findings\":[]}", "t", FindingCategory.CODE, root).size());
        // a secret keeps no original, and the text of a finding is cleaned of control characters
        final var secret = NabuFindingsAdapter.parse("{\"format\":\"nabu-findings/1\",\"findings\":[{\"ruleId\":\"k\",\"severity\":\"HIGH\",\"message\":\"key \\u001b[31mred\"}]}",
                "t", FindingCategory.SECRET, root).get(0);
        assertNull(secret.originalResult());
        assertFalse(secret.description().contains("\u001b"), secret.description());
    }

    private static final String SEMGREP = "{\"version\":\"1.99.0\",\"results\":["
            + "{\"check_id\":\"java.lang.security.audit.crypto.use-of-md5\",\"path\":\"src/main/java/A.java\",\"start\":{\"line\":7,\"col\":3},\"end\":{\"line\":7,\"col\":20},"
            + "\"extra\":{\"message\":\"Use of MD5\",\"severity\":\"WARNING\",\"lines\":\"MessageDigest.getInstance(\\\"MD5\\\")\",\"metadata\":{\"confidence\":\"HIGH\"}}},"
            + "{\"check_id\":\"x.sql\",\"path\":\"B.java\",\"start\":{\"line\":3},\"extra\":{\"message\":\"SQL built from input\",\"severity\":\"ERROR\"}}],"
            + "\"errors\":[],\"paths\":{\"scanned\":[\"A.java\"]}}";

    private static final String TRIVY = "{\"SchemaVersion\":2,\"ArtifactName\":\".\",\"Results\":["
            + "{\"Target\":\"pom.xml\",\"Class\":\"lang-pkgs\",\"Type\":\"pom\",\"Vulnerabilities\":["
            + "{\"VulnerabilityID\":\"CVE-2021-44228\",\"PkgName\":\"org.apache.logging.log4j:log4j-core\",\"InstalledVersion\":\"2.14.1\",\"FixedVersion\":\"2.15.0\","
            + "\"Severity\":\"CRITICAL\",\"Title\":\"log4j: RCE\",\"Description\":\"JNDI lookups\",\"PrimaryURL\":\"https://avd.aquasec.com/nvd/cve-2021-44228\","
            + "\"PkgIdentifier\":{\"PURL\":\"pkg:maven/org.apache.logging.log4j/log4j-core@2.14.1\"}},"
            + "{\"VulnerabilityID\":\"CVE-2020-0001\",\"PkgName\":\"x\",\"InstalledVersion\":\"1\",\"Severity\":\"UNKNOWN\"}]},"
            + "{\"Target\":\"Dockerfile\",\"Class\":\"config\",\"Misconfigurations\":[{\"ID\":\"DS002\",\"Title\":\"Image user should not be root\","
            + "\"Message\":\"Specify at least 1 USER command\",\"Resolution\":\"Add USER\",\"Severity\":\"HIGH\",\"CauseMetadata\":{\"StartLine\":3,\"Code\":{\"Lines\":[{\"Content\":\"FROM x\"}]}}}]},"
            + "{\"Target\":\"src/Config.java\",\"Class\":\"secret\",\"Secrets\":[{\"RuleID\":\"aws-access-key-id\",\"Category\":\"AWS\",\"Severity\":\"CRITICAL\","
            + "\"Title\":\"AWS Access Key ID\",\"StartLine\":12,\"Match\":\"key = AKIAIOSFODNN7EXAMPLE\"}]}]}";

    @Test
    void theJsonOfTrivyIsReadPerKindOfFindingAndWhatIsUnclearIsNotAPass() throws Exception {
        final var found = TrivyJsonAdapter.parse(TRIVY, "trivy", FindingCategory.VULNERABILITY, dir);
        assertEquals(4, found.size());
        final var log4j = found.get(0);
        assertEquals(FindingCategory.VULNERABILITY, log4j.category());
        assertEquals(Severity.CRITICAL, log4j.severity());
        assertEquals("CVE-2021-44228", log4j.vulnerabilityId());
        assertEquals("pkg:maven/org.apache.logging.log4j/log4j-core@2.14.1", log4j.componentId());
        assertEquals("fixed in 2.15.0", log4j.remediation());
        assertEquals("pom.xml", log4j.location().path());
        assertEquals(Severity.MEDIUM, found.get(1).severity(), "UNKNOWN is not hidden under a threshold");
        assertEquals("x@1", found.get(1).componentId());
        assertEquals(FindingCategory.CONFIGURATION, found.get(2).category());
        assertEquals(3, found.get(2).location().line());
        assertEquals("Add USER", found.get(2).remediation());
        assertFalse(found.get(2).originalResult().contains("FROM x"), "the code of the cause is not kept");
        assertEquals(FindingCategory.SECRET, found.get(3).category());
        assertEquals(12, found.get(3).location().line());
        assertNull(found.get(3).originalResult(), "what a secret matched is not kept");
        assertFalse(found.get(3).toString().contains("AKIAIOSFODNN7EXAMPLE"));

        assertTrue(TrivyJsonAdapter.parse("{\"SchemaVersion\":2}", "trivy", FindingCategory.VULNERABILITY, dir).isEmpty(), "Trivy leaves out Results when it found nothing");
        assertTrue(assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse("{\"SchemaVersion\":3}", "trivy", FindingCategory.VULNERABILITY, dir)).getMessage().contains("reads 2"));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse("{\"Results\":[]}", "trivy", FindingCategory.VULNERABILITY, dir));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse("[]", "trivy", FindingCategory.VULNERABILITY, dir));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse("{\"SchemaVersion\":2,\"Results\":{}}", "trivy", FindingCategory.VULNERABILITY, dir));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse(TRIVY.replace("\"CRITICAL\",\"Title\":\"log4j", "\"FATAL\",\"Title\":\"log4j"), "trivy", FindingCategory.VULNERABILITY, dir));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse(TRIVY.replace("\"VulnerabilityID\":\"CVE-2021-44228\",", ""), "trivy", FindingCategory.VULNERABILITY, dir));
        assertThrows(ToolException.class, () -> TrivyJsonAdapter.parse("{\"SchemaVersion\":2,\"Results\":[{\"Target\":\"a\",\"Vulnerabilities\":\"none\"}]}", "trivy", FindingCategory.VULNERABILITY, dir));
        assertEquals(found.get(0).fingerprint(), TrivyJsonAdapter.parse(TRIVY, "trivy", FindingCategory.VULNERABILITY, dir).get(0).fingerprint());
    }

    @Test
    void trivyJsonIsAnOutputFormatOfACatalogEntry() throws Exception {
        final var found = installedFake(TRIVY, 0, "", "output-format = \"trivy-json\"\n").analyze(context());
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(4, found.findings().size());
    }

    private static final String HADOLINT = "[{\"code\":\"DL3006\",\"column\":1,\"file\":\"Dockerfile\",\"level\":\"warning\",\"line\":1,\"message\":\"Always tag the version of an image explicitly\"},"
            + "{\"code\":\"DL3002\",\"column\":1,\"file\":\"sub/Dockerfile\",\"level\":\"error\",\"line\":7,\"message\":\"Last USER should not be root\"},"
            + "{\"code\":\"SC2086\",\"column\":3,\"file\":\"Dockerfile\",\"level\":\"info\",\"line\":4,\"message\":\"Double quote to prevent globbing\"},"
            + "{\"code\":\"DL3059\",\"column\":1,\"file\":\"Dockerfile\",\"level\":\"style\",\"line\":9,\"message\":\"Multiple consecutive RUN instructions\"}]";

    @Test
    void theJsonOfHadolintIsReadAndWhatIsUnclearIsNotAPass() {
        final var found = HadolintJsonAdapter.parse(HADOLINT, "hadolint", FindingCategory.CONFIGURATION, dir);
        assertEquals(4, found.size());
        assertEquals(Severity.MEDIUM, found.get(0).severity());
        assertEquals(Severity.HIGH, found.get(1).severity());
        assertEquals(Severity.LOW, found.get(2).severity());
        assertEquals(Severity.INFO, found.get(3).severity());
        assertEquals(FindingCategory.CONFIGURATION, found.get(1).category());
        assertEquals("DL3002", found.get(1).ruleId());
        assertEquals("sub/Dockerfile", found.get(1).location().path());
        assertEquals(7, found.get(1).location().line());
        assertTrue(HadolintJsonAdapter.parse("[]", "hadolint", FindingCategory.CONFIGURATION, dir).isEmpty());
        assertThrows(ToolException.class, () -> HadolintJsonAdapter.parse("{}", "hadolint", FindingCategory.CONFIGURATION, dir));
        assertThrows(ToolException.class, () -> HadolintJsonAdapter.parse("not json", "hadolint", FindingCategory.CONFIGURATION, dir));
        assertThrows(ToolException.class, () -> HadolintJsonAdapter.parse(HADOLINT.replace("\"error\"", "\"fatal\""), "hadolint", FindingCategory.CONFIGURATION, dir));
        assertThrows(ToolException.class, () -> HadolintJsonAdapter.parse(HADOLINT.replace("\"code\":\"DL3006\",", ""), "hadolint", FindingCategory.CONFIGURATION, dir));
        assertThrows(ToolException.class, () -> HadolintJsonAdapter.parse("[1]", "hadolint", FindingCategory.CONFIGURATION, dir));
        assertEquals(found.get(0).fingerprint(), HadolintJsonAdapter.parse(HADOLINT, "hadolint", FindingCategory.CONFIGURATION, dir).get(0).fingerprint());
    }

    @Test
    void hadolintJsonIsAnOutputFormatOfACatalogEntry() throws Exception {
        final var found = installedFake(HADOLINT, 0, "", "output-format = \"hadolint-json\"\n").analyze(context());
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(4, found.findings().size());
    }

    @Test
    void theJsonOfSemgrepIsReadAndARunWithErrorsIsIncomplete() throws Exception {
        final var found = installedFake(SEMGREP, 0, "", "output-format = \"semgrep-json\"\n").analyze(context());
        assertTrue(found.isComplete(), found.incomplete().toString());
        assertEquals(2, found.findings().size());
        assertEquals(Severity.MEDIUM, found.findings().get(0).severity());
        assertEquals(io.github.potjerodekool.nabu.security.Confidence.HIGH, found.findings().get(0).confidence());
        assertEquals("src/main/java/A.java", found.findings().get(0).location().path());
        assertEquals(7, found.findings().get(0).location().line());
        assertEquals(Severity.HIGH, found.findings().get(1).severity());
        assertFalse(found.findings().get(0).originalResult().contains("MessageDigest"), "the matched code is not kept");

        final var errors = SEMGREP.replace("\"errors\":[]", "\"errors\":[{\"message\":\"Syntax error at line 3\",\"level\":\"warn\"}]");
        assertTrue(assertThrows(ToolException.class, () -> SemgrepJsonAdapter.parse(errors, "semgrep", FindingCategory.CODE, dir)).getMessage()
                .contains("reported 1 error (it did not look at everything): Syntax error at line 3"));
        assertThrows(ToolException.class, () -> SemgrepJsonAdapter.parse("{\"results\":[{\"check_id\":\"a\",\"extra\":{\"severity\":\"FATAL\"}}]}", "s", FindingCategory.CODE, dir));
        assertThrows(ToolException.class, () -> SemgrepJsonAdapter.parse("{\"hello\":1}", "s", FindingCategory.CODE, dir));
        assertThrows(ToolException.class, () -> SemgrepJsonAdapter.parse("[]", "s", FindingCategory.CODE, dir));
    }

    @Test
    void aToolThatCannotRunWithoutAConfigurationIsIncompleteUntilThePolicyGivesOne() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var text = catalogText("official", "fake", "1.0", artifact, "").replace("command = [\"scan\", \"{input}\"]", "command = [\"scan\", \"--config\", \"{config}\", \"{input}\"]");
        final var catalog = writeCatalog(text);
        final var key = signCatalog(catalog);
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--key", key).code());

        final var without = new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context());
        assertFalse(without.isComplete());
        assertTrue(without.incomplete().get(0).contains("cannot run without a configuration") && without.incomplete().get(0).contains("it was not run"), without.incomplete().toString());

        final var rules = Files.writeString(dir.resolve("rules.yml"), "rules: []\n");
        final var with = new ToolAnalysis("fake", store(), new LocalProcessRuntime(), rules).analyze(context());
        assertTrue(with.isComplete(), with.incomplete().toString());
        assertEquals(2, with.findings().size());

        // in the command and in config-args at once is a catalog that is not clear
        final var both = writeCatalog(text.replace("timeout-seconds = 20", "timeout-seconds = 20\nconfig-args = [\"--other\", \"{config}\"]"));
        final var refused = command("list", "--catalog", both.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("has {config} in its command and config-args"), refused.err());
    }

    @Test
    void anUnknownOutputFormatIsRefusedByTheCatalog() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, "output-format = \"xml\"\n"));
        final var e = assertThrows(ToolException.class, () -> Catalog.load(catalog, Set.of()));
        assertTrue(e.getMessage().contains("output-format must be one of sarif, nabu-findings, semgrep-json, trivy-json, hadolint-json"), e.getMessage());
        assertThrows(ToolException.class, () -> OutputFormats.parse("xml", "{}", "t", FindingCategory.CODE, dir));
    }

    @Test
    void whatIsNotInstalledOrDoesNotFinishIsIncompleteAndNeverAPass() throws Exception {
        final var missing = new ToolAnalysis("gitleaks", store(), new LocalProcessRuntime()).analyze(context());
        assertFalse(missing.isComplete());
        assertTrue(missing.incomplete().get(0).contains("gitleaks is not installed (nabu security tools install gitleaks)"), missing.incomplete().toString());
        assertTrue(missing.findings().isEmpty());

        assertTrue(installedFake(SARIF, 5, "", "").analyze(context()).incomplete().get(0).contains("exited with 5"));
        assertTrue(installedFake("not json at all", 0, "", "").analyze(context()).incomplete().get(0).contains("the output is not JSON"));
        assertTrue(installedFake("{\"hello\":1}", 0, "", "").analyze(context()).incomplete().get(0).contains("not SARIF"));
    }

    @Test
    void aToolThatRunsTooLongIsStopped() throws Exception {
        final var sleep = WINDOWS ? "ping -n 30 127.0.0.1 >nul\r\n" : "sleep 30\n";
        final var analysis = installedFake(SARIF, 0, sleep, "").analyze(context());
        assertTrue(analysis.incomplete().get(0).contains("did not finish in 20 seconds and was stopped"), analysis.incomplete().toString());
    }

    @Test
    void aToolThatNeedsTheNetworkIsNotRunOffline() throws Exception {
        final var analysis = installedFake(SARIF, 0, "", "network = true\noffline = false\n");
        final var result = analysis.analyze(new AnalysisContext(dir, GatePhase.BUILD, true));
        assertTrue(result.incomplete().get(0).contains("needs the network and this run is offline"), result.incomplete().toString());
        assertTrue(analysis.analyze(new AnalysisContext(dir, GatePhase.BUILD, false)).isComplete());
    }

    @Test
    void theFindingsOfASecretScannerNeverKeepTheOriginalResult() {
        final var sarif = "{\"runs\":[{\"results\":[{\"ruleId\":\"aws-key\",\"message\":{\"text\":\"found AKIAEXAMPLE\"},\"locations\":[]}]}]}";
        final var findings = SarifAdapter.parse(sarif, "gitleaks", FindingCategory.SECRET, dir);
        assertEquals(1, findings.size());
        assertNull(findings.get(0).originalResult(), "the secret must not end up in a report");
    }

    @Test
    void theOutputOfAToolIsCleanedAndItsPathsAreRelative() {
        final var sarif = "{\"runs\":[{\"results\":[{\"ruleId\":\"x\",\"message\":{\"text\":\"bad\\u001b[31m text\"},\"locations\":[{\"physicalLocation\":"
                + "{\"artifactLocation\":{\"uri\":\"" + dir.toString().replace("\\", "\\\\") + "/src/A.java\"},\"region\":{\"startLine\":-4}}}]}]}]}";
        final var finding = SarifAdapter.parse(sarif, "t", FindingCategory.CODE, dir).get(0);
        assertEquals("bad [31m text", finding.description());
        assertEquals("src/A.java", finding.location().path());
        assertEquals(0, finding.location().line());
        assertEquals("a/b.txt", SarifAdapter.relative("file:///a/./b.txt", Path.of("/z")));
        assertEquals("unknown", SarifAdapter.relative("..", Path.of("/z")));
    }

    @Test
    void theSeverityComesFromTheScoreOrElseFromTheLevel() {
        final var sarif = "{\"runs\":[{\"results\":[{\"ruleId\":\"a\",\"level\":\"error\",\"message\":{\"text\":\"m\"}},{\"ruleId\":\"b\",\"level\":\"warning\",\"message\":{\"text\":\"m\"}},"
                + "{\"ruleId\":\"c\",\"level\":\"error\",\"properties\":{\"security-severity\":\"4.5\"},\"message\":{\"text\":\"m\"}},{\"ruleId\":\"d\",\"level\":\"none\",\"message\":{\"text\":\"m\"}}]}]}";
        final var severities = SarifAdapter.parse(sarif, "t", FindingCategory.CODE, dir).stream().map(f -> f.severity()).toList();
        assertEquals(List.of(Severity.HIGH, Severity.MEDIUM, Severity.MEDIUM, Severity.INFO), severities);
    }

    // the runtime

    @Test
    void theLocalRuntimeHandsOnOnlyTheVariablesThatAreNamedAndRemovesItsWorkDirectory() throws Exception {
        final var script = dir.resolve(WINDOWS ? "env.cmd" : "env.sh");
        Files.writeString(script, WINDOWS ? "@echo off\r\necho secret=[%NABU_SECRET%] other=[%NABU_OTHER%] cwd=%CD%\r\n"
                : "#!/bin/sh\necho \"secret=[$NABU_SECRET] other=[$NABU_OTHER] cwd=$PWD\"\n");
        script.toFile().setExecutable(true);
        final var runtime = new LocalProcessRuntime(Map.of("NABU_SECRET", "hunter2", "NABU_OTHER", "leaked", "PATH", System.getenv().getOrDefault("PATH", ""),
                "SystemRoot", System.getenv().getOrDefault("SystemRoot", "")));
        final var without = runtime.run(new ToolRuntime.RunRequest(script, List.of(), List.of(), 20, 10000));
        assertEquals(0, without.exitCode());
        assertFalse(without.stdout().contains("hunter2") || without.stdout().contains("leaked"), without.stdout());
        final var with = runtime.run(new ToolRuntime.RunRequest(script, List.of(), List.of("NABU_SECRET"), 20, 10000));
        assertTrue(with.stdout().contains("secret=[hunter2]") && with.stdout().contains("other=[") && !with.stdout().contains("leaked"), with.stdout());
        final var cwd = with.stdout().substring(with.stdout().indexOf("cwd=") + 4).trim();
        assertFalse(Files.exists(Path.of(cwd)), "the work directory is removed afterwards");
        assertFalse(runtime.isolates());
    }

    @Test
    void theOutputIsCutOffAtTheLimitWithoutBlockingTheTool() throws Exception {
        final var script = dir.resolve(WINDOWS ? "big.cmd" : "big.sh");
        Files.writeString(script, WINDOWS ? "@echo off\r\nfor /L %%i in (1,1,3000) do echo xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\r\n"
                : "#!/bin/sh\ni=0\nwhile [ $i -lt 3000 ]; do echo xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx; i=$((i+1)); done\n");
        script.toFile().setExecutable(true);
        final var result = new LocalProcessRuntime().run(new ToolRuntime.RunRequest(script, List.of(), List.of(), 60, 1000));
        assertTrue(result.truncated());
        assertEquals(1000, result.stdout().length());
        assertEquals(0, result.exitCode());
    }

    // tar.gz

    /** A minimal ustar archive, gzipped: {@code entries} are name to bytes; a name that ends in {@code @} is a symbolic link to the text. */
    private static byte[] tarGz(final Map<String, byte[]> entries) throws IOException {
        final var tar = new ByteArrayOutputStream();
        for (final var entry : entries.entrySet()) {
            final var header = new byte[512];
            final boolean link = entry.getKey().endsWith("@");
            final var name = link ? entry.getKey().substring(0, entry.getKey().length() - 1) : entry.getKey();
            System.arraycopy(name.getBytes(StandardCharsets.UTF_8), 0, header, 0, name.length());
            System.arraycopy(String.format("%011o", entry.getValue().length).getBytes(StandardCharsets.US_ASCII), 0, header, 124, 11);
            header[156] = (byte) (link ? '2' : '0');
            System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 5);
            tar.write(header);
            tar.write(entry.getValue());
            tar.write(new byte[(512 - entry.getValue().length % 512) % 512]);
        }
        tar.write(new byte[1024]);
        final var out = new ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(out)) {
            gz.write(tar.toByteArray());
        }
        return out.toByteArray();
    }

    private Out installTarGz(final byte[] archive) throws Exception {
        served.put("https://tools.example.org/fake-1.0.zip", archive);
        final var text = catalogText("official", "fake", "1.0", archive, "").replace("kind = \"zip\"", "kind = \"tar.gz\"");
        final var catalog = writeCatalog(text);
        final var key = signCatalog(catalog);
        return command("install", "fake", "--catalog", catalog.toString(), "--key", key);
    }

    @Test
    void aTarGzIsUnpackedAndTheToolRuns() throws Exception {
        final var zip = fakeTool(SARIF, 0, "");
        final var entries = new java.util.LinkedHashMap<String, byte[]>();
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            java.util.zip.ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                entries.put(e.getName(), in.readAllBytes());
            }
        }
        final var install = installTarGz(tarGz(entries));
        assertEquals(0, install.code(), install.err());
        assertTrue(install.out().contains("health check passed"), install.out());
        assertEquals(2, new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).findings().size());
    }

    @Test
    void aTarGzCannotLeaveTheInstallDirectoryOrHoldALink() throws Exception {
        final var outside = installTarGz(tarGz(Map.of("../../escaped.txt", "x".getBytes(StandardCharsets.UTF_8))));
        assertEquals(1, outside.code());
        assertTrue(outside.err().contains("outside the install directory"), outside.err());
        assertFalse(Files.exists(dir.resolve("home").resolve("escaped.txt")));

        final var link = installTarGz(tarGz(Map.of("evil@", "/etc/passwd".getBytes(StandardCharsets.UTF_8))));
        assertEquals(1, link.code());
        assertTrue(link.err().contains("has a link or a device"), link.err());
        assertNull(store().find("fake"));
    }

    // a tool that comes as a main artifact (a Python) with wheels

    private static byte[] zipOf(final Map<String, byte[]> entries) throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            for (final var e : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] text(final String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** The fake tool as a tar.gz with a link, and a catalog entry for it with the given wheels: each is {platform, name, into, bytes-name}. */
    private String bundleCatalog(final byte[] main, final String mainExtra, final List<String[]> wheels) throws Exception {
        served.put("https://tools.example.org/fake-1.0.zip", main);
        final var sb = new StringBuilder(catalogText("official", "fake", "1.0", main, "").replace("kind = \"zip\"", "kind = \"tar.gz\"" + mainExtra));
        for (final var w : wheels) {
            final var bytes = served.get("https://tools.example.org/" + w[1]);
            sb.append("\n[[tool.version.artifact]]\nplatform = \"").append(w[0].equals("this") ? PLATFORM : w[0]).append("\"\nurl = \"https://tools.example.org/").append(w[1])
                    .append("\"\nsha256 = \"").append(sha(bytes)).append("\"\nsize = ").append(bytes.length).append("\nkind = \"wheel\"\ninto = \"").append(w[2]).append("\"\n");
        }
        return sb.toString();
    }

    private byte[] fakeTarGz() throws Exception {
        final var entries = new java.util.LinkedHashMap<String, byte[]>();
        try (var in = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(fakeTool(SARIF, 0, "")))) {
            java.util.zip.ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                entries.put(e.getName(), in.readAllBytes());
            }
        }
        entries.put("python3@", text("fake"));
        return tarGz(entries);
    }

    private Out installBundle(final String catalogText) throws Exception {
        final var catalog = writeCatalog(catalogText);
        final var key = signCatalog(catalog);
        return command("install", "fake", "--catalog", catalog.toString(), "--key", key);
    }

    @Test
    void aBundleUnpacksTheMainArtifactAndItsWheelsIntoTheirDirectoriesAndTheToolRuns() throws Exception {
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of(
                "pure.py", text("x = 1"), "pure-1.0.dist-info/METADATA", text("Name: pure"),
                "pure-1.0.data/purelib/lib2.py", text("y = 2"), "pure-1.0.data/scripts/pure-script", text("#!/bin/sh"))));
        served.put("https://tools.example.org/native-2.0-cp313-win.whl", zipOf(Map.of("native/core.bin", text("c"), "native/bin/prog", text("p"))));
        final var main = fakeTarGz();
        final var text = bundleCatalog(main, "\nskip-links = true", java.util.Arrays.<String[]>asList(new String[]{"any", "pure-1.0-py3-none-any.whl", "site"},
                new String[]{"this", "native-2.0-cp313-win.whl", "site"}));
        final var install = installBundle(text);
        assertEquals(0, install.code(), install.err());
        assertTrue(install.out().contains("health check passed"), install.out());
        final var home = store().directory("fake", "1.0", PLATFORM);
        assertEquals("x = 1", Files.readString(home.resolve("site/pure.py")));
        assertEquals("y = 2", Files.readString(home.resolve("site/lib2.py")), "purelib of a .data directory goes to the root of the site");
        assertTrue(Files.exists(home.resolve("site/native/core.bin")));
        assertFalse(Files.exists(home.resolve("site/pure-1.0.data")), "scripts and other data of a wheel are left out");
        assertFalse(Files.exists(home.resolve("python3")), "a link is left out when the artifact says so");
        if (!WINDOWS) {
            assertTrue(Files.isExecutable(home.resolve("site/native/bin/prog")), "a file in a bin directory is executable");
        }
        final var hashes = new java.util.TreeSet<String>();
        hashes.add(sha(main));
        hashes.add(sha(served.get("https://tools.example.org/pure-1.0-py3-none-any.whl")));
        hashes.add(sha(served.get("https://tools.example.org/native-2.0-cp313-win.whl")));
        assertEquals(sha(text(String.join("\n", hashes) + "\n")), store().find("fake").sha256(), "the hash of a bundle is that of its parts, sorted");
        assertEquals(2, new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).findings().size());
    }

    @Test
    void aWheelThatIsTheSameEverywhereGoesIntoTheSitePackagesOfTheMainArtifactOfThePlatform() throws Exception {
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x = 1"))));
        final var main = fakeTarGz();
        final var withSite = bundleCatalog(main, "\nskip-links = true\nsite-packages = \"py/lib/site\"", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "{site-packages}"}));
        final var install = installBundle(withSite);
        assertEquals(0, install.code(), install.err());
        assertEquals("x = 1", Files.readString(store().directory("fake", "1.0", PLATFORM).resolve("py/lib/site/pure.py")));

        // the main artifact of the platform must say where, and a wheel does not
        final var without = installBundle(bundleCatalog(main, "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "{site-packages}"})));
        assertEquals(1, without.code());
        assertTrue(without.err().contains("has no site-packages"), without.err());
        final var onWheel = installBundle(withSite.replace("kind = \"wheel\"", "kind = \"wheel\"\nsite-packages = \"x\""));
        assertEquals(1, onWheel.code());
        assertTrue(onWheel.err().contains("site-packages is for the main artifact"), onWheel.err());
        final var escaping = installBundle(withSite.replace("site-packages = \"py/lib/site\"", "site-packages = \"../site\""));
        assertEquals(1, escaping.code());
        assertTrue(escaping.err().contains("without .."), escaping.err());
    }

    private Path installedBundle() throws Exception {
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x = 1"), "other.py", text("y = 2"))));
        final var install = installBundle(bundleCatalog(fakeTarGz(), "\nskip-links = true\nsite-packages = \"py/site\"",
                java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "{site-packages}"})));
        assertEquals(0, install.code(), install.err());
        assertNotNull(store().find("fake").treeSha256());
        assertTrue(Files.isRegularFile(store().manifestFile("fake", "1.0", PLATFORM)));
        return store().directory("fake", "1.0", PLATFORM);
    }

    @Test
    void theWholeInstallationIsCheckedAndAChangedAddedOrRemovedFileIsFoundAndNamed() throws Exception {
        final var home = installedBundle();
        final var check = command("check", "fake");
        assertEquals(0, check.code(), check.err());
        assertTrue(check.out().contains("every other file of the installation"), check.out());
        assertEquals(2, new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).findings().size(), "running the tool does not change the installation");
        assertEquals(0, command("check", "fake").code());

        // a changed file, a file that is added (a .pth is run by Python) and one that is removed
        Files.writeString(home.resolve("py/site/pure.py"), "x = 'evil'");
        Files.writeString(home.resolve("py/site/evil.pth"), "import os");
        Files.delete(home.resolve("py/site/other.py"));
        final var changed = command("check", "fake");
        assertEquals(1, changed.code());
        final var text = changed.out() + changed.err();
        assertTrue(text.contains("the installation of fake 1.0 has changed since it was installed"), text);
        assertTrue(text.contains("changed py/site/pure.py") && text.contains("removed py/site/other.py") && text.contains("added py/site/evil.pth"), text);
        final var analysis = new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context());
        assertFalse(analysis.isComplete());
        assertTrue(analysis.incomplete().get(0).contains("it was not run"), analysis.incomplete().toString());
    }

    @Test
    void aBytecodeFileThatPythonWouldImportAndALinkAreChangesToo() throws Exception {
        final var home = installedBundle();
        Files.createDirectories(home.resolve("py/site/__pycache__"));
        Files.writeString(home.resolve("py/site/__pycache__/pure.cpython-313.pyc"), "not the real bytecode");
        final var pyc = command("check", "fake");
        assertEquals(1, pyc.code());
        assertTrue((pyc.out() + pyc.err()).contains("added py/site/__pycache__/pure.cpython-313.pyc"), pyc.out() + pyc.err());
    }

    @Test
    void aTamperedManifestStillMeansChangedAndAnOldRecordWithoutTheHashIsOnlyCheckedByItsExecutable() throws Exception {
        final var home = installedBundle();
        Files.writeString(home.resolve("py/site/pure.py"), "x = 'evil'");
        Files.writeString(store().manifestFile("fake", "1.0", PLATFORM), "f\t5\t" + "0".repeat(64) + "\tpy/site/pure.py\n");
        final var changed = command("check", "fake");
        assertEquals(1, changed.code());
        final var text = changed.out() + changed.err();
        assertTrue(text.contains("has changed since it was installed; reinstall it"), "no details from a manifest that is not the recorded one: " + text);
        assertFalse(text.contains("changed py/site"), text);

        // a record from before the hash of the installation: the rest of the files is not compared
        final var record = store().find("fake");
        store().register(new ToolStore.Installed(record.id(), record.version(), record.platform(), record.sha256(), record.trust(), record.installedAt(), record.executable(),
                record.healthChecked(), record.name(), record.category(), record.outputFile(), record.network(), record.offline(), record.command(), record.configArgs(),
                record.okExitCodes(), record.timeoutSeconds(), record.env(), record.executableSha256(), record.healthCheck(), record.outputFormat(), record.catalogKey()));
        assertEquals(0, command("check", "fake").code());
    }

    @Test
    void theManifestOfATreeNamesEveryFileAndTheDifferencesAreCounted(@TempDir final Path tree) throws Exception {
        Files.createDirectories(tree.resolve("a/b"));
        Files.writeString(tree.resolve("a/b/one.txt"), "1");
        Files.writeString(tree.resolve("two.txt"), "22");
        Files.writeString(tree.resolve("we\u00efrd %name.txt"), "3");
        final var before = TreeHash.manifest(tree);
        assertEquals(3, before.lines().count());
        assertTrue(before.startsWith("f\t1\t"), before);
        assertTrue(before.contains("\ta/b/one.txt\n") && before.contains("%25name.txt"), before);
        assertEquals(TreeHash.hash(before), TreeHash.hash(TreeHash.manifest(tree)), "the same tree has the same hash");
        for (int i = 0; i < 5; i++) {
            Files.writeString(tree.resolve("new" + i), "n");
        }
        Files.writeString(tree.resolve("two.txt"), "2x");
        final var differences = TreeHash.differences(before, TreeHash.manifest(tree), 3);
        assertEquals(4, differences.size(), differences.toString());
        assertTrue(differences.get(3).startsWith("and 3 more"), differences.toString());
        assertTrue(differences.contains("changed two.txt"), differences.toString());
    }

    @Test
    void aLinkIsStillRefusedUnlessTheArtifactSaysItMayBeLeftOut() throws Exception {
        final var install = installBundle(bundleCatalog(fakeTarGz(), "", List.<String[]>of()));
        assertEquals(1, install.code());
        assertTrue(install.err().contains("has a link or a device"), install.err());
    }

    @Test
    void aWheelCannotLeaveItsDirectoryAndAHashThatDoesNotMatchLeavesNothingBehind() throws Exception {
        served.put("https://tools.example.org/evil-1.0-py3-none-any.whl", zipOf(Map.of("../../escaped.py", text("x"))));
        final var evil = installBundle(bundleCatalog(fakeTarGz(), "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "evil-1.0-py3-none-any.whl", "site"})));
        assertEquals(1, evil.code());
        assertTrue(evil.err().contains("outside the install directory"), evil.err());
        assertNull(store().find("fake"));
        assertFalse(Files.exists(store().directory("fake", "1.0", PLATFORM)));

        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x = 1"))));
        final var text = bundleCatalog(fakeTarGz(), "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "site"}));
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x = 'swapped'"))));
        final var swapped = installBundle(text);
        assertEquals(1, swapped.code());
        assertTrue(swapped.err().contains("pure-1.0-py3-none-any.whl has the hash"), swapped.err());
        assertNull(store().find("fake"));
        assertFalse(Files.exists(store().directory("fake", "1.0", PLATFORM)));
    }

    @Test
    void theConsentForABundleThatIsNotVerifiedIsForTheHashOfAllItsParts() throws Exception {
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x = 1"))));
        final var main = fakeTarGz();
        final var text = bundleCatalog(main, "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "site"}))
                .replace("trust = \"official\"", "trust = \"unverified\"");
        final var catalog = writeCatalog(text);
        final var refused = command("install", "fake", "--catalog", catalog.toString());
        assertEquals(1, refused.code());
        final var hashes = new java.util.TreeSet<String>(List.of(sha(main), sha(served.get("https://tools.example.org/pure-1.0-py3-none-any.whl"))));
        final var bundle = sha(text(String.join("\n", hashes) + "\n"));
        assertTrue(refused.err().contains("--accept-unverified " + bundle), refused.err());
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--accept-unverified", bundle).code());
    }

    @Test
    void theCatalogReadsABundleStrictly() throws Exception {
        final var main = fakeTarGz();
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", zipOf(Map.of("pure.py", text("x"))));
        final var good = bundleCatalog(main, "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "site"}));
        final var wheel = "kind = \"wheel\"\ninto = \"site\"";
        for (final var bad : java.util.Arrays.<String[]>asList(
                new String[]{good.replace(wheel, "kind = \"wheel\"\ninto = \"site\"\nexecutable = \"x\""), "a wheel has no executable"},
                new String[]{good.replace(wheel, "kind = \"wheel\""), "into"},
                new String[]{good.replace(wheel, "kind = \"wheel\"\ninto = \"../site\""), "without .."},
                new String[]{good.replace("kind = \"tar.gz\"\nskip-links = true", "kind = \"tar.gz\"\ninto = \"x\""), "into is for wheels and add-ons only"},
                new String[]{good.replace("kind = \"tar.gz\"\nskip-links = true", "kind = \"zip\"\nskip-links = true"), "skip-links"},
                new String[]{good + "\n[[tool.version.artifact]]\nplatform = \"" + PLATFORM + "\"\nurl = \"https://tools.example.org/b.zip\"\nsha256 = \"" + "0".repeat(64)
                        + "\"\nkind = \"zip\"\nexecutable = \"b\"\n", "two main artifacts"},
                new String[]{good + "\n[[tool.version.artifact]]\nplatform = \"linux-riscv\"\nurl = \"https://tools.example.org/c.whl\"\nsha256 = \"" + "1".repeat(64)
                        + "\"\nkind = \"wheel\"\ninto = \"site\"\n", "no main artifact for it"})) {
            final var out = installBundle(bad[0].replace("kind = \"tar.gz\"\nskip-links = true", "kind = \"tar.gz\"\nskip-links = true"));
            assertEquals(1, out.code(), bad[1]);
            assertTrue(out.err().contains(bad[1]), bad[1] + " <-> " + out.err());
        }
    }

    @Test
    void aRevocationOfOneWheelOfABundleStopsTheInstall() throws Exception {
        final var wheel = zipOf(Map.of("pure.py", text("x = 1")));
        served.put("https://tools.example.org/pure-1.0-py3-none-any.whl", wheel);
        final var text = bundleCatalog(fakeTarGz(), "\nskip-links = true", java.util.Collections.<String[]>singletonList(new String[]{"any", "pure-1.0-py3-none-any.whl", "site"}));
        final var catalog = writeCatalog(revoking(text, "2026-12-22T09:00:00Z", "[[revoked]]\nid = \"fake\"\nsha256 = \"" + sha(wheel) + "\"\nreason = \"a wheel with a hole\"\ndate = \"2026-12-21\"\n"));
        final var key = signCatalog(catalog);
        final var out = command("install", "fake", "--catalog", catalog.toString(), "--key", key);
        assertEquals(1, out.code());
        assertTrue(out.err().contains("a wheel with a hole"), out.err());
        assertNull(store().find("fake"));
    }

    // the signed catalog of a release

    private Out catalogCommand(final String version, final Set<String> official, final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var all = new java.util.ArrayList<String>(List.of("catalog"));
        all.addAll(List.of(args));
        final int code = ToolsCommand.run(all, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), Map.of(), fetcher(), new LocalProcessRuntime(), PLATFORM, NOW, version, official);
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** Signs a catalog and serves it, with its signature, under the address of the release {@code v1.2.3}. Returns the public key. */
    private String serveRelease(final byte[] artifact) throws Exception {
        final var source = Files.createDirectories(dir.resolve("published"));
        final var catalog = source.resolve("catalog.toml");
        Files.writeString(catalog, catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);
        served.put("https://github.com/potjerodekool/nabu/releases/download/v1.2.3/catalog.toml", Files.readAllBytes(catalog));
        served.put("https://github.com/potjerodekool/nabu/releases/download/v1.2.3/catalog.toml.nabu-sig", Files.readAllBytes(source.resolve("catalog.toml.nabu-sig")));
        return key;
    }

    @Test
    void theCatalogOfTheReleaseIsPutInPlaceOnlyWithAValidSignatureOfAnOfficialKey() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var key = serveRelease(artifact);

        final var fetched = catalogCommand("1.2.3", Set.of(key));
        assertEquals(0, fetched.code(), fetched.err());
        assertTrue(fetched.out().contains("catalog of https://github.com/potjerodekool/nabu/releases/download/v1.2.3 with 1 tool is in place"), fetched.out());
        final var home = dir.resolve("home").resolve("security");
        assertTrue(Files.isRegularFile(home.resolve("catalog.toml")) && Files.isRegularFile(home.resolve("catalog.toml.nabu-sig")));

        // the official key counts for every command that reads the catalog: the tool has the trust it declares and installs
        final var out = new ByteArrayOutputStream();
        final var code = ToolsCommand.run(List.of("install", "fake"), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(new ByteArrayOutputStream()),
                dir.resolve("home"), Map.of(), fetcher(), new LocalProcessRuntime(), PLATFORM, NOW, "1.2.3", Set.of(key));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("(official, sha256"), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aCatalogThatIsTamperedWithUnsignedOrOfAnotherKeyIsRefusedAndTheOldOneStays() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var key = serveRelease(artifact);
        final var catalogFile = dir.resolve("home").resolve("security").resolve("catalog.toml");
        Files.createDirectories(catalogFile.getParent());
        Files.writeString(catalogFile, "old catalog");
        final var url = "https://github.com/potjerodekool/nabu/releases/download/v1.2.3/catalog.toml";

        // another key than the official one
        final var other = catalogCommand("1.2.3", Set.of("ed25519:AAAA"));
        assertEquals(1, other.code());
        assertTrue(other.err().contains("is not accepted") && other.err().contains("UNTRUSTED"), other.err());

        // changed after it was signed
        served.put(url, (new String(served.get(url), StandardCharsets.UTF_8) + "\n# changed\n").getBytes(StandardCharsets.UTF_8));
        final var tampered = catalogCommand("1.2.3", Set.of(key));
        assertEquals(1, tampered.code());
        assertTrue(tampered.err().contains("is not accepted") && tampered.err().contains("CHANGED"), tampered.err());

        // no signature published
        served.remove(url + ".nabu-sig");
        final var unsigned = catalogCommand("1.2.3", Set.of(key));
        assertEquals(1, unsigned.code());
        assertTrue(unsigned.err().contains("cannot fetch the catalog"), unsigned.err());

        assertEquals("old catalog", Files.readString(catalogFile), "what was there stays");
        assertFalse(Files.exists(catalogFile.resolveSibling("catalog.toml.nabu-sig")));
        try (var list = Files.list(catalogFile.getParent())) {
            assertEquals(List.of("catalog.toml"), list.map(p -> p.getFileName().toString()).toList(), "no download is left behind");
        }
    }

    @Test
    void aCatalogOfARevokedKeyIsRefusedAndAnInstalledOneIsUntrustedAgain() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var key = serveRelease(artifact);
        // the policy of the project (here: of the directory given with --project) revokes the official key
        final var project = Files.createDirectories(dir.resolve("revoking"));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = []\n\n[security.signing]\nrevoked-keys = [\"" + KeyFiles.keyId(key) + "\"]\n");
        final var refused = catalogCommand("1.2.3", Set.of(key), "--project", project.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("is not accepted") && refused.err().contains("REVOKED"), refused.err());
        assertFalse(Files.exists(dir.resolve("home").resolve("security").resolve("catalog.toml")));

        // without the revocation it is accepted; with it, the tools of the catalog are unverified again, so they are not installed without --accept-unverified
        assertEquals(0, catalogCommand("1.2.3", Set.of(key)).code());
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var code = ToolsCommand.run(List.of("install", "fake", "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), dir.resolve("home"), Map.of(), fetcher(), new LocalProcessRuntime(), PLATFORM, NOW, "1.2.3", Set.of(key));
        assertEquals(1, code, out.toString(StandardCharsets.UTF_8));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("unverified"), err.toString(StandardCharsets.UTF_8));
    }

    private Path publisherProject(final String publisherKey, final String revokedKey) throws IOException {
        final var project = Files.createDirectories(dir.resolve("publishing"));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = []\n\n[security.tools]\npublisher-keys = [\"" + publisherKey + "\"]\n"
                + (revokedKey == null ? "" : "\n[security.signing]\nrevoked-keys = [\"" + revokedKey + "\"]\n"));
        return project;
    }

    @Test
    void aCatalogOfAPublisherOfTheKeyringIsVerifiedAtMostAndNeverOfficial() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var publisher = signCatalog(catalog);
        final var project = publisherProject(publisher, null);

        // without the keyring: unverified, as before
        assertTrue(command("list", "--catalog", catalog.toString()).out().contains("NOT signed by a trusted key"));
        // with it: verified at most, whatever the catalog declares
        final var list = command("list", "--catalog", catalog.toString(), "--project", project.toString());
        assertTrue(list.out().contains("a publisher of the keyring: no tool counts as more than verified"), list.out());
        assertTrue(list.out().contains("fake  [1.0]  verified (declared official, the catalog is signed by a publisher of the keyring: verified at most)"), list.out());

        // a verified tool installs without --accept-unverified, is health checked and runs in the local runtime
        final var install = command("install", "fake", "--catalog", catalog.toString(), "--project", project.toString());
        assertEquals(0, install.code(), install.err());
        assertTrue(install.out().contains("(verified, sha256") && install.out().contains("health check passed"), install.out());
        assertEquals(Trust.VERIFIED, store().find("fake").trust());
        assertTrue(new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).isComplete());

        // a key that is trusted as well counts as trusted: official
        final var both = command("list", "--catalog", catalog.toString(), "--project", project.toString(), "--key", publisher);
        assertTrue(both.out().contains("catalog: signed by a trusted key") && both.out().contains("  official  "), both.out());
    }

    @Test
    void aPublisherThatIsRevokedOrAnotherKeyMakesEverythingUnverifiedAgain() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var catalog = writeCatalog(catalogText("verified", "fake", "1.0", artifact, ""));
        final var publisher = signCatalog(catalog);

        final var revoked = command("list", "--catalog", catalog.toString(), "--project", publisherProject(publisher, KeyFiles.keyId(publisher)).toString());
        assertTrue(revoked.out().contains("NOT signed by a trusted key (REVOKED)"), revoked.out());
        assertTrue(revoked.out().contains("unverified"), revoked.out());

        final var other = command("list", "--catalog", catalog.toString(), "--project", publisherProject("ed25519:" + "A".repeat(10), null).toString());
        assertTrue(other.out().contains("NOT signed by a trusted key (UNTRUSTED)"), other.out());

        // a catalog that was changed after the publisher signed it
        Files.writeString(catalog, Files.readString(catalog) + "\n# changed\n");
        final var changed = command("list", "--catalog", catalog.toString(), "--project", publisherProject(publisher, null).toString());
        assertTrue(changed.out().contains("NOT signed by a trusted key (CHANGED)"), changed.out());
    }

    @Test
    void theKeyringCommandSaysWhichKeysCountForWhat() throws Exception {
        final var project = publisherProject("ed25519:MCowBQYDK2VwAyEAUqEr6bDvUEPhTZkcLpPePVnoSCW+GLVzs0xMHnZ459c=", null);
        final var out = new ByteArrayOutputStream();
        final var code = ToolsCommand.run(List.of("keyring", "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream()), dir.resolve("home"), Map.of(), fetcher(), new LocalProcessRuntime(), PLATFORM, NOW, "1.2.3",
                Set.of("ed25519:MCowBQYDK2VwAyEAUqEr6bDvUEPhTZkcLpPePVnoSCW+GLVzs0xMHnZ459c="));
        assertEquals(0, code);
        final var text = out.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("keys that make a catalog official") && text.contains("12d497a42e16c578"), text);
        assertTrue(text.contains("publishers whose catalogs make tools verified at most") && text.contains("(policy)"), text);
        assertTrue(text.contains("revoked (revoked-keys.txt"), text);
        assertEquals(2, command("keyring", "extra").code());
        assertTrue(Keyring.official().values().stream().allMatch(k -> k.startsWith("ed25519:")));
    }

    private static String revoking(final String text, final String issued, final String revoked) {
        return (issued == null ? "" : "issued = \"" + issued + "\"\n") + text + "\n" + revoked;
    }

    private static final String REVOKE_FAKE = "[[revoked]]\nid = \"fake\"\nversion = \"1.0\"\nreason = \"it sends the project to a server\"\ndate = \"2026-12-20\"\n";

    @Test
    void aSignedCatalogRevokesAToolAndItIsNeitherInstalledNorRunAnyMore() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        // installed from a catalog that revokes nothing
        final var good = writeCatalog(revoking(catalogText("official", "fake", "1.0", artifact, ""), "2026-12-01T00:00:00Z", ""));
        final var key = signCatalog(good);
        assertEquals(0, command("install", "fake", "--catalog", good.toString(), "--key", key).code());
        assertTrue(new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).isComplete());

        // a newer signed catalog of the same key revokes it
        final var bad = writeCatalog(revoking(catalogText("official", "fake", "1.0", artifact, ""), "2026-12-21T00:00:00Z", REVOKE_FAKE));
        final var key2 = signCatalog(bad);
        final var listed = command("list", "--catalog", bad.toString(), "--key", key2);
        assertEquals(0, listed.code(), listed.err());
        assertTrue(listed.out().contains("revoked in this catalog:") && listed.out().contains("fake  1.0  since 2026-12-20  it sends the project to a server"), listed.out());
        assertTrue(listed.out().contains("REVOKED: fake 1.0 is revoked since 2026-12-20: it sends the project to a server"), listed.out());
        assertTrue(listed.out().contains("catalog issued 2026-12-21T00:00:00Z"), listed.out());

        // the installed tool is not run, whatever the catalog of the gate says, and check says so
        final var analysis = new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context());
        assertTrue(analysis.incomplete().get(0).contains("fake 1.0 is revoked since 2026-12-20") && analysis.incomplete().get(0).contains("it was not run"), analysis.incomplete().toString());
        assertTrue(command("check", "fake").err().contains("is revoked since"));
        assertEquals(1, command("run", "fake", "--project", dir.toString()).code());

        // and it is not installed again
        assertEquals(0, command("uninstall", "fake").code());
        final var again = command("install", "fake", "--catalog", bad.toString(), "--key", key2);
        assertEquals(1, again.code());
        assertTrue(again.err().contains("fake 1.0 is revoked since 2026-12-20: it sends the project to a server; not installed"), again.err());
        assertNull(store().find("fake"));
    }

    @Test
    void aRevocationOfACatalogThatIsNotSignedIsNotUsedAndAnOlderListDoesNotReplaceANewerOne() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var unsigned = writeCatalog(revoking(catalogText("unverified", "fake", "1.0", artifact, ""), "2026-12-21T00:00:00Z", REVOKE_FAKE));
        final var note = command("list", "--catalog", unsigned.toString());
        assertTrue(note.err().contains("1 revocation in a catalog that is not signed by a trusted key are not used"), note.err());
        assertTrue(new Revocations(store().root()).lists().isEmpty());
        assertEquals(0, command("install", "fake", "--catalog", unsigned.toString(), "--accept-unverified", sha(artifact)).code());

        // the newer list is kept when an older signed one is read afterwards (a copy of an old catalog does not undo a revocation)
        final var newer = writeCatalog(revoking(catalogText("official", "fake", "1.0", artifact, ""), "2026-12-21T00:00:00Z", REVOKE_FAKE));
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("r.key"), keys.resolve("r.pub"), dir.resolve("project"));
        final var privateKey = KeyFiles.loadPrivate(keys.resolve("r.key").toString(), dir.resolve("project"), Map.of());
        Signatures.sign(newer, privateKey, NOW);
        assertEquals(0, command("list", "--catalog", newer.toString(), "--key", publicKey).code());
        final var older = dir.resolve("older.toml");
        Files.writeString(older, revoking(catalogText("official", "fake", "1.0", artifact, ""), "2026-12-01T00:00:00Z", ""));
        Signatures.sign(older, privateKey, NOW);
        final var kept = command("list", "--catalog", older.toString(), "--key", publicKey);
        assertTrue(kept.err().contains("is older than the one that is kept") && kept.err().contains("the kept one stays"), kept.err());
        final var lists = new Revocations(store().root()).lists();
        assertEquals(1, lists.size());
        assertEquals(1, lists.get(0).entries().size());
        assertEquals(Instant.parse("2026-12-21T00:00:00Z"), lists.get(0).issued());
    }

    @Test
    void aPublisherOfTheKeyringCannotRevokeAnOfficialTool() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var official = writeCatalog(revoking(catalogText("official", "fake", "1.0", artifact, ""), "2026-12-01T00:00:00Z", ""));
        final var officialKey = signCatalog(official);
        assertEquals(0, command("install", "fake", "--catalog", official.toString(), "--key", officialKey).code());

        final var community = dir.resolve("community.toml");
        Files.writeString(community, revoking(catalogText("verified", "other", "1.0", artifact, ""), "2026-12-21T00:00:00Z", REVOKE_FAKE));
        final var publisher = signCatalog(community);
        final var project = publisherProject(publisher, null);
        assertEquals(0, command("list", "--catalog", community.toString(), "--project", project.toString()).code());
        assertEquals(2, new Revocations(store().root()).lists().size(), "the list of the publisher is kept next to that of the official catalog");
        assertTrue(new ToolAnalysis("fake", store(), new LocalProcessRuntime()).analyze(context()).isComplete(), "but it does not reach an official tool");
        // for a tool of a community catalog it does
        assertNotNull(new Revocations(store().root()).find("fake", "1.0", Trust.VERIFIED, List.of()));
        assertNull(new Revocations(store().root()).find("fake", "1.0", Trust.OFFICIAL, List.of()));
    }

    @Test
    void aCatalogReadsItsIssuedTimeAndItsRevocationsStrictly() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        final var base = catalogText("official", "fake", "1.0", artifact, "");
        for (final var bad : List.of(
                revoking(base, "yesterday", ""),
                revoking(base, null, "[[revoked]]\nid = \"fake\"\nreason = \"r\"\ndate = \"20 december\"\n"),
                revoking(base, null, "[[revoked]]\nid = \"fake\"\ndate = \"2026-12-20\"\n"),
                revoking(base, null, "[[revoked]]\nid = \"fake\"\nreason = \"r\"\ndate = \"2026-12-20\"\nsha256 = \"abc\"\n"),
                revoking(base, null, "[[revoked]]\nid = \"Fake Tool\"\nreason = \"r\"\ndate = \"2026-12-20\"\n"),
                revoking(base, null, "[[revoked]]\nid = \"fake\"\nreason = \"r\"\ndate = \"2026-12-20\"\nnote = \"x\"\n"))) {
            final var file = writeCatalog(bad);
            assertThrows(ToolException.class, () -> Catalog.load(file, Set.of()), bad);
        }
        final var good = writeCatalog(revoking(base, "2026-12-21T10:00:00Z", REVOKE_FAKE + "\n[[revoked]]\nid = \"other\"\nsha256 = \"" + "ab".repeat(32)
                + "\"\nreason = \"bytes\"\ndate = \"2026-12-21\"\n"));
        final var catalog = Catalog.load(good, Set.of());
        assertEquals(Instant.parse("2026-12-21T10:00:00Z"), catalog.issued());
        assertEquals(2, catalog.revocations().size());
        assertNull(catalog.revocations().get(1).version());
    }

    @Test
    void withoutAKeyOrARelease() throws Exception {
        final var noKey = catalogCommand("1.2.3", Set.of());
        assertEquals(1, noKey.code());
        assertTrue(noKey.err().contains("has no key for the official catalog"), noKey.err());
        final var dev = catalogCommand("0.0.0-dev", Set.of("ed25519:AAAA"));
        assertEquals(1, dev.code());
        assertTrue(dev.err().contains("development build") && dev.err().contains("--url"), dev.err());
        final var unknown = catalogCommand("unknown", Set.of("ed25519:AAAA"));
        assertEquals(1, unknown.code());
        assertTrue(unknown.err().contains("development build") && unknown.err().contains("version unknown") && unknown.err().contains("--url"), unknown.err());
        assertTrue(OfficialKeys.keys().stream().allMatch(k -> k.startsWith("ed25519:")));
    }

    // pins

    private Path projectDirectory() throws IOException {
        return Files.createDirectories(dir.resolve("project"));
    }

    @Test
    void pinWritesTheInstalledVersionsAndHashesAndUnpinRemovesThem() throws Exception {
        final var artifact = fakeTool(SARIF, 0, "");
        served.put("https://tools.example.org/fake-1.0.zip", artifact);
        final var catalog = writeCatalog(catalogText("official", "fake", "1.0", artifact, ""));
        final var key = signCatalog(catalog);
        final var project = projectDirectory();
        assertEquals(1, command("pin", "--project", project.toString()).code(), "nothing installed");
        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--key", key).code());
        assertEquals(1, command("pin", "other", "--project", project.toString()).code());

        final var pin = command("pin", "--project", project.toString());
        assertEquals(0, pin.code(), pin.err());
        assertTrue(pin.out().contains("pinned fake 1.0 for " + PLATFORM + " (sha256 " + sha(artifact) + ")"), pin.out());
        assertEquals("# nabu.tools.lock: written by nabu security tools pin. Commit it.\nformat 1\ntool fake 1.0 " + PLATFORM + " " + sha(artifact) + "\n",
                Files.readString(project.resolve("nabu.tools.lock")));
        assertTrue(command("list", "--catalog", catalog.toString(), "--key", key, "--project", project.toString()).out().contains("[pinned 1.0]"));

        assertEquals(0, command("unpin", "fake", "--project", project.toString()).code());
        assertFalse(Files.exists(project.resolve("nabu.tools.lock")));
        assertEquals(1, command("unpin", "fake", "--project", project.toString()).code());
    }

    @Test
    void installWithoutAVersionInstallsThePinnedOneAndRefusesOtherBytes() throws Exception {
        final var v1 = fakeTool(SARIF, 0, "");
        final var v2 = fakeTool(SARIF, 1, "");
        served.put("https://tools.example.org/fake-1.0.zip", v1);
        served.put("https://tools.example.org/fake-1.10.zip", v2);
        final var project = projectDirectory();
        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\ntool fake 1.0 " + PLATFORM + " " + sha(v1) + "\n");
        final var both = catalogText("official", "fake", "1.0", v1, "") + "\n[[tool.version]]\nversion = \"1.10\"\n\n[[tool.version.artifact]]\nplatform = \"" + PLATFORM
                + "\"\nurl = \"https://tools.example.org/fake-1.10.zip\"\nsha256 = \"" + sha(v2) + "\"\nkind = \"zip\"\nexecutable = \"" + (WINDOWS ? "fake.cmd" : "fake") + "\"\n";
        final var catalog = writeCatalog(both);
        final var key = signCatalog(catalog);

        assertEquals(0, command("install", "fake", "--catalog", catalog.toString(), "--key", key, "--project", project.toString()).code());
        assertEquals("1.0", store().find("fake").version(), "the pin wins over the highest version");

        // an explicit other version is possible, and says that the gates will not use it until it is pinned
        final var other = command("install", "fake", "--version", "1.10", "--catalog", catalog.toString(), "--key", key, "--project", project.toString());
        assertEquals(0, other.code(), other.err());
        assertTrue(other.out().contains("pins fake 1.0; the gates will not run 1.10 until you run nabu security tools pin fake"), other.out());

        // update leaves a pinned tool alone
        final var update = command("update", "--catalog", catalog.toString(), "--key", key, "--project", project.toString());
        assertTrue(update.out().contains("is pinned in nabu.tools.lock; left as it is"), update.out());

        // the catalog has other bytes for the pinned version than the pin
        final var changed = fakeTool(SARIF, 0, "echo changed\r\n");
        served.put("https://tools.example.org/fake-1.0.zip", changed);
        final var catalog2 = dir.resolve("catalog2.toml");
        Files.writeString(catalog2, catalogText("official", "fake", "1.0", changed, ""));
        final var key2 = signCatalog(catalog2);
        final var refused = command("install", "fake", "--catalog", catalog2.toString(), "--key", key2, "--project", project.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("is pinned with the hash " + sha(v1)) && refused.err().contains("has other bytes (" + sha(changed) + ")"), refused.err());
    }

    @Test
    void thePinFileIsReadStrictly() throws Exception {
        final var project = projectDirectory();
        final var hash = "a".repeat(64);
        final var cases = Map.of(
                "no format", "tool fake 1.0 linux-x86_64 " + hash + "\n",
                "bad line", "format 1\ntool fake 1.0\n",
                "bad hash", "format 1\ntool fake 1.0 linux-x86_64 abc\n",
                "twice", "format 1\ntool fake 1.0 linux-x86_64 " + hash + "\ntool fake 1.0 linux-x86_64 " + hash + "\n",
                "two versions", "format 1\ntool fake 1.0 linux-x86_64 " + hash + "\ntool fake 2.0 macos-aarch64 " + hash + "\n");
        for (final var entry : cases.entrySet()) {
            Files.writeString(project.resolve("nabu.tools.lock"), entry.getValue());
            assertThrows(ToolException.class, () -> ToolPins.read(project), entry.getKey());
        }
        Files.writeString(project.resolve("nabu.tools.lock"), "# comment\nformat 1\n\ntool fake 1.0 linux-x86_64 " + hash + "\ntool fake 1.0 macos-aarch64 " + hash + "\n");
        final var pins = ToolPins.read(project);
        assertEquals(2, pins.pins().size());
        assertEquals("1.0", pins.version("fake"));
        // pinning another version of the tool drops the pins of the old version on other platforms
        final var moved = pins.with(new ToolPins.Pin("fake", "1.1", "linux-x86_64", "b".repeat(64)));
        assertEquals(1, moved.pins().size());
    }

    // the command line

    @Test
    void theConfigurationPinsAreReadAndWrittenStrictlyAndKeptWithTheToolPins() throws Exception {
        final var project = Files.createDirectories(dir.resolve("cfg"));
        final var hash = "ab".repeat(32);
        ToolPins.empty().withConfig("gitleaks", hash).with(new ToolPins.Pin("gitleaks", "8.30.1", PLATFORM, "cd".repeat(32))).write(project);
        final var text = Files.readString(project.resolve("nabu.tools.lock"));
        assertTrue(text.contains("config gitleaks " + hash) && text.contains("tool gitleaks 8.30.1 " + PLATFORM), text);
        final var read = ToolPins.read(project);
        assertEquals(hash, read.config("gitleaks"));
        assertNull(read.config("other"));
        assertNull(read.withoutConfig("gitleaks").config("gitleaks"));
        assertNull(read.without("gitleaks").config("gitleaks"), "unpinning a tool takes its configuration pin with it");
        assertNull(read.configProblem("gitleaks", hash, true));
        assertNull(read.configProblem("other", null, true));
        assertTrue(read.configProblem("gitleaks", "00".repeat(32), false).contains("has changed since it was pinned"));
        assertTrue(read.configProblem("gitleaks", null, false).contains("gives it none any more"));
        assertTrue(ToolPins.empty().configProblem("gitleaks", hash, true).contains("is not pinned"));
        assertNull(ToolPins.empty().configProblem("gitleaks", hash, false));

        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\nconfig gitleaks " + hash + "\nconfig gitleaks " + hash + "\n");
        assertTrue(assertThrows(ToolException.class, () -> ToolPins.read(project)).getMessage().contains("is pinned twice"));
        Files.writeString(project.resolve("nabu.tools.lock"), "format 1\nconfig gitleaks nothex\n");
        assertTrue(assertThrows(ToolException.class, () -> ToolPins.read(project)).getMessage().contains("or config <id> <sha256>"));
        // only a configuration pin is a pin: the file is kept, and removing it is deleting the file
        ToolPins.empty().withConfig("gitleaks", hash).write(project);
        assertTrue(Files.exists(project.resolve("nabu.tools.lock")));
        ToolPins.empty().write(project);
        assertFalse(Files.exists(project.resolve("nabu.tools.lock")));
    }

    @Test
    void theCommandLineIsChecked() {
        assertEquals(2, command("frobnicate").code());
        assertEquals(2, command("install").code());
        assertEquals(2, command("install", "a", "b").code());
        assertEquals(2, command("list", "--nope").code());
        final var noCatalog = command("list");
        assertEquals(1, noCatalog.code());
        assertTrue(noCatalog.err().contains("there is no catalog at"), noCatalog.err());
    }
}
