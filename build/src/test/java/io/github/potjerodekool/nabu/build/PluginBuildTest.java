package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.WorkspaceBuilder.Status;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.sbom.LockPins;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compiler plugins of a project: resolved from a repository with their libraries, locked, checked for a signature by a pinned key, and run by the
 * compiler. The plugin is a real one: a code transformer that, through a class of its own library, writes the name of every compilation unit it
 * sees to the file of the system property {@value #MARKER}.
 */
class PluginBuildTest {

    private static final String MARKER = "nabu.test.plugin.marker";
    private static final String GROUP = "com.acme";

    @TempDir
    Path dir;

    private Path repo;
    private Path home;
    private Path workspace;
    private Path projectFile;
    private Path marker;
    private TestPgp.Signer signer;
    private byte[] pluginJar;
    private byte[] libJar;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(dir.resolve("repo"));
        home = Files.createDirectories(dir.resolve("home"));
        workspace = Files.createDirectories(dir.resolve("ws"));
        projectFile = workspace.resolve("project.toml");
        marker = dir.resolve("marker.txt");
        System.setProperty(MARKER, marker.toString());
        signer = TestPgp.generate();
        new KeyStore(home).write(signer.fingerprint(), signer.publicKey());

        final Path classes = Files.createDirectories(dir.resolve("plugin-classes"));
        compile(classes, Map.of(
                "acme/lib/Marks.java", """
                        package acme.lib;
                        public final class Marks {
                            public static void mark(String what) {
                                try {
                                    java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("%s")), what + "\\n",
                                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                                } catch (java.io.IOException e) {
                                    throw new java.io.UncheckedIOException(e);
                                }
                            }
                        }
                        """.formatted(MARKER),
                "acme/plugin/MarkingTransformer.java", """
                        package acme.plugin;
                        public class MarkingTransformer implements io.github.potjerodekool.nabu.tools.transform.spi.CodeTransformer {
                            @Override
                            public void transform(io.github.potjerodekool.nabu.tree.CompilationUnit unit) {
                                acme.lib.Marks.mark("seen");
                            }
                        }
                        """));
        final byte[] lib = jar(classes, "acme/lib/", Map.of());
        final byte[] plugin = jar(classes, "acme/plugin/", Map.of("plugin.xml", """
                <plugin>
                    <id>com.acme.marking</id>
                    <version>1.0</version>
                    <extensions>
                        <code-transformer implementationClass="acme.plugin.MarkingTransformer"/>
                    </extensions>
                </plugin>
                """));
        publish("marks", "1.0", lib, "", true);
        pluginJar = plugin;
        libJar = lib;
        publish("marking-plugin", "1.0", plugin, "<dependencies><dependency><groupId>" + GROUP + "</groupId><artifactId>marks</artifactId>"
                + "<version>1.0</version></dependency></dependencies>", true);

        Files.writeString(projectFile, """
                [workspace]
                members = ["app"]

                [java]
                min = 21

                [repositories]
                local = "%s"

                [plugins]
                "com.acme:marking-plugin" = { version = "1.0" }
                """.formatted(repo.toUri()));
        Files.createDirectories(workspace.resolve("app/src/main/java/app"));
        Files.writeString(workspace.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1.0\"\n");
        Files.writeString(workspace.resolve("app/src/main/java/app/App.java"), "package app; public class App { public static String text() { return \"app\"; } }\n");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(MARKER);
    }

    @Test
    void aPluginWhoseKeyIsNotPinnedStopsTheBuildBeforeItRuns() {
        final var e = assertThrows(BuildException.class, this::build);

        assertTrue(e.getMessage().contains("pkg:maven/com.acme/marking-plugin@1.0: NOT_PINNED"), e.getMessage());
        assertTrue(e.getMessage().contains("pkg:maven/com.acme/marks@1.0: NOT_PINNED"), "its library must be signed too: " + e.getMessage());
        assertTrue(e.getMessage().contains("nabu security deps keys pin"), e.getMessage());
        assertFalse(Files.exists(marker), "the plugin did not run");
    }

    @Test
    void aSignedAndPinnedPluginRunsInTheCompilerWithItsLibraryAndIsLocked() throws Exception {
        assertThrows(BuildException.class, this::build);   // writes the lock, the key is not pinned yet
        pin();

        final var outcome = build();

        assertEquals(Status.BUILT, outcome.modules().getFirst().status());
        assertTrue(Files.readString(marker).contains("seen"), "the transformer ran, with its library");
        final var lock = LockFile.read(workspace.resolve("nabu.lock"));
        final var plugins = lock.module("app" + WorkspaceBuilder.PLUGINS);
        assertNotNull(plugins, "the plugins have a group of their own in nabu.lock");
        assertEquals(List.of("com.acme:marking-plugin:1.0", "com.acme:marks:1.0"),
                plugins.artifacts().stream().map(a -> a.coordinates().toString()).sorted().toList());
        assertTrue(lock.module("app").artifacts().isEmpty(), "a plugin is not on the class path of the module");
    }

    @Test
    void aChangedPluginDoesNotMatchTheLock() throws Exception {
        assertThrows(BuildException.class, this::build);
        pin();
        build();
        // republished with other bytes, and the cache forgotten
        publish("marking-plugin", "1.0", "other bytes".getBytes(StandardCharsets.UTF_8), "", true);
        deleteTree(dir.resolve("home/repository"));

        final var e = assertThrows(BuildException.class, this::build);

        assertTrue(e.getMessage().contains("is not the file the lock has"), e.getMessage());
    }

    @Test
    void anUnsignedPluginStopsTheBuild() throws Exception {
        Files.delete(repo.resolve("com/acme/marking-plugin/1.0/marking-plugin-1.0.jar.asc"));
        assertThrows(BuildException.class, this::build);
        pin();

        final var e = assertThrows(BuildException.class, this::build);

        assertTrue(e.getMessage().contains("pkg:maven/com.acme/marking-plugin@1.0: UNSIGNED"), e.getMessage());
        assertFalse(Files.exists(marker));
    }

    @Test
    void aModuleCanSwitchOffAPluginOfTheProject() throws Exception {
        Files.writeString(workspace.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1.0\"\n\n"
                + "[plugins]\n\"com.acme:marking-plugin\" = { enabled = false }\n");

        final var outcome = build();

        assertEquals(Status.BUILT, outcome.modules().getFirst().status());
        assertFalse(Files.exists(marker));
        assertNull(LockFile.read(workspace.resolve("nabu.lock")).module("app" + WorkspaceBuilder.PLUGINS));
    }

    @Test
    void aPluginWithoutVersionTakesTheOneOfPluginManagement() throws Exception {
        Files.writeString(projectFile, Files.readString(projectFile)
                .replace("[plugins]\n\"com.acme:marking-plugin\" = { version = \"1.0\" }", "[plugin-management]\n\"com.acme:marking-plugin\" = { version = \"1.0\" }"));
        Files.writeString(workspace.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1.0\"\n\n"
                + "[plugins]\n\"com.acme:marking-plugin\" = {}\n");
        assertThrows(BuildException.class, this::build);
        pin();

        build();

        assertTrue(Files.readString(marker).contains("seen"));
    }

    @Test
    void aMarketplaceIdIsResolvedPinnedOnFirstUseAndLocked() throws Exception {
        useMarketplaceId();
        final var web = new Web();
        web.maven("1.0", signer);

        final var outcome = build(web);

        assertEquals(Status.BUILT, outcome.modules().getFirst().status());
        assertTrue(Files.readString(marker).contains("seen"));
        assertTrue(outcome.warnings().stream().anyMatch(w -> w.contains("trusting key " + signer.fingerprint())), outcome.warnings().toString());
        final var lock = LockFile.read(workspace.resolve("nabu.lock"));
        assertEquals(signer.fingerprint(), lock.plugin(ID, "1.0").key());
        assertEquals(List.of(signer.fingerprint()), lock.pinsOf(GROUP));
        // the readers of Nabu Secure read the lock too, and changing the pins keeps the plugin lines
        final Path file = workspace.resolve("nabu.lock");
        LockPins.write(file, LockReader.readPins(file));
        assertEquals(lock.format(), Files.readString(file));

        // with the lock the marketplace is not asked
        web.marketplace.clear();
        deleteTree(workspace.resolve("app/target"));
        assertEquals(Status.BUILT, build(web).modules().getFirst().status());
    }

    @Test
    void aKeyThatChangedIsRefusedUntilItIsAccepted() throws Exception {
        useMarketplaceId();
        final var web = new Web();
        web.maven("1.0", signer);
        build(web);
        final var other = TestPgp.generate();
        publish("marking-plugin", "1.1", pluginJar, "<dependencies><dependency><groupId>" + GROUP + "</groupId><artifactId>marks</artifactId>"
                + "<version>1.0</version></dependency></dependencies>", false);
        final Path jar = repo.resolve("com/acme/marking-plugin/1.1/marking-plugin-1.1.jar");
        Files.write(jar.resolveSibling(jar.getFileName() + ".asc"), other.sign(pluginJar, Instant.parse("2025-01-01T00:00:00Z")));
        web.maven("1.1", other);
        final String before = Files.readString(projectFile);

        final var refused = run(web, "update");

        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("signed by another key than before"), refused.err());
        assertEquals(before, Files.readString(projectFile), "nothing is changed");

        final var accepted = run(web, "update", ID, "--accept-key", other.fingerprint());

        assertEquals(0, accepted.code(), accepted.err());
        assertTrue(accepted.out().contains(ID + " 1.0 -> 1.1"), accepted.out());
        assertTrue(Files.readString(projectFile).contains("\"" + ID + "\" = { version = \"1.1\" }"));
        final var lock = LockFile.read(workspace.resolve("nabu.lock"));
        assertNull(lock.plugin(ID, "1.0"));
        assertEquals(List.of(other.fingerprint()), lock.pinsOf(GROUP));
    }

    @Test
    void pluginsAreAddedListedAndRemovedByCommand() throws Exception {
        Files.writeString(projectFile, Files.readString(projectFile).replace("\"com.acme:marking-plugin\" = { version = \"1.0\" }", "# none yet"));
        final var web = new Web();
        web.maven("1.0", signer);

        final var added = run(web, "add", ID);

        assertEquals(0, added.code(), added.err());
        assertTrue(Files.readString(projectFile).contains("# none yet\n"), "the file keeps its comments");
        assertTrue(Files.readString(projectFile).contains("\"" + ID + "\" = { version = \"1.0\" }"));
        assertTrue(added.out().contains("trusting key " + signer.fingerprint()), added.out());
        assertTrue(run(web, "list").out().contains(ID + "@1.0  project.toml [plugins]  key " + signer.fingerprint()));
        assertEquals(1, run(web, "add", ID).code(), "twice");
        build(web);
        assertTrue(Files.readString(marker).contains("seen"));

        final var removed = run(web, "remove", ID);

        assertEquals(0, removed.code(), removed.err());
        assertFalse(Files.readString(projectFile).contains(ID));
        final var lock = LockFile.read(workspace.resolve("nabu.lock"));
        assertTrue(lock.plugins().isEmpty());
        assertNull(lock.module("app" + WorkspaceBuilder.PLUGINS));
    }

    @Test
    void aJarThatTheMarketplaceDidNotCheckIsRefused() throws Exception {
        useMarketplaceId();
        final var web = new Web();
        web.maven("1.0", signer);
        web.put(ID, web.marketplace.get(ID).replace(sha(pluginJar), sha(libJar)));

        final var e = assertThrows(BuildException.class, () -> build(web));

        assertTrue(e.getMessage().contains("is not the file that the marketplace checked"), e.getMessage());
        assertFalse(Files.exists(marker));
    }

    @Test
    void aPluginOfAGitHubReleaseIsCheckedAgainstItsKeyAndRuns() throws Exception {
        useMarketplaceId();
        final var web = new Web();
        final var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (final var entry : Map.of("marking.jar", pluginJar, "lib/marks.jar", libJar).entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
            }
        }
        final Path release = Files.createDirectories(dir.resolve("release"));
        final Path zip = Files.write(release.resolve("marking-1.0.zip"), bytes.toByteArray());
        final Path keys = Files.createDirectories(dir.resolve("keys"));
        final String publicKey = KeyFiles.generate(keys.resolve("private"), keys.resolve("public"), workspace);
        Signatures.sign(zip, KeyFiles.loadPrivate(keys.resolve("private").toString(), workspace, Map.of()), Instant.now());
        web.files.put("https://dl.test/marking-1.0.zip", zip);
        web.files.put("https://dl.test/marking-1.0.zip.nabu-sig", Signatures.signatureFile(zip));
        web.put(ID, answer("{\"type\":\"github\",\"githubRepository\":\"acme/marking\"}", "x", publicKey,
                "1.0", "https://dl.test/marking-1.0.zip", sha(bytes.toByteArray())));

        assertEquals(Status.BUILT, build(web).modules().getFirst().status());
        assertTrue(Files.readString(marker).contains("seen"));

        // the same zip, but the lock says another key signed it
        final Path lockFile = workspace.resolve("nabu.lock");
        final String other = KeyFiles.generate(keys.resolve("private2"), keys.resolve("public2"), workspace);
        Files.writeString(lockFile, Files.readString(lockFile).replace(publicKey, other));
        deleteTree(workspace.resolve("app/target"));
        final var e = assertThrows(BuildException.class, () -> build(web));
        assertTrue(e.getMessage().contains("not trusted"), e.getMessage());
    }

    private static final String ID = "com.acme.marking";

    private void useMarketplaceId() throws IOException {
        Files.writeString(projectFile, Files.readString(projectFile).replace("\"com.acme:marking-plugin\"", "\"" + ID + "\""));
    }

    private static String sha(final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String answer(final String source, final String fingerprint, final String publicKey, final String version, final String url,
                                 final String sha256) {
        return "{\"plugin\":{\"id\":\"" + ID + "\",\"kind\":\"compiler-plugin\",\"name\":\"Marking\",\"description\":\"marks\"},"
                + "\"source\":" + source + ",\"key\":{\"fingerprint\":\"" + fingerprint + "\",\"publicKey\":\""
                + publicKey.replace("\r", "").replace("\n", "\\n") + "\"},\"versions\":[{\"version\":\"" + version + "\",\"status\":\"OK\","
                + "\"artifactUrl\":\"" + url + "\",\"sha256\":\"" + sha256 + "\"}]}";
    }

    /** A marketplace at https://market.test, the repository of the test at https://repo.test, and other https files. */
    private final class Web implements Transport {
        final Map<String, String> marketplace = new java.util.HashMap<>();
        final Map<String, Path> files = new java.util.HashMap<>();

        void put(final String id, final String answer) {
            marketplace.put(id, answer);
        }

        void maven(final String version, final TestPgp.Signer key) throws Exception {
            put(ID, answer("{\"type\":\"maven\",\"repositoryUrl\":\"https://repo.test\",\"coordinates\":\"com.acme:marking-plugin\"}",
                    key.fingerprint(), new String(key.publicKey(), StandardCharsets.US_ASCII), version,
                    "https://repo.test/com/acme/marking-plugin/" + version + "/marking-plugin-" + version + ".jar", sha(pluginJar)));
        }

        @Override
        public boolean download(final java.net.URI uri, final Path target) throws IOException {
            final String url = uri.toString();
            if (url.startsWith("file:")) {
                return new Transport.Default().download(uri, target);
            }
            if (url.startsWith("https://market.test/api/v1/plugins/")) {
                final String answer = marketplace.get(url.substring(url.lastIndexOf('/') + 1));
                if (answer != null) {
                    Files.writeString(target, answer);
                }
                return answer != null;
            }
            final Path file = url.startsWith("https://repo.test/") ? repo.resolve(url.substring("https://repo.test/".length())) : files.get(url);
            if (file == null || !Files.isRegularFile(file)) {
                return false;
            }
            Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        }
    }

    private Map<String, String> marketEnvironment() {
        return Map.of("NABU_MARKETPLACE_URL", "https://market.test");
    }

    private WorkspaceBuilder.Outcome build(final Web web) {
        return new WorkspaceBuilder(home.resolve("repository"), web)
                .withSecurity(home, marketEnvironment(), dir.resolve("secdata"))
                .build(projectFile, List.of(), WorkspaceBuilder.Options.defaults());
    }

    private record Run(int code, String out, String err) {
    }

    private Run run(final Web web, final String... args) {
        final var out = new java.io.ByteArrayOutputStream();
        final var err = new java.io.ByteArrayOutputStream();
        final var command = new java.util.ArrayList<>(List.of("plugins"));
        command.addAll(List.of(args));
        final int code = new BuildCommand(workspace, home.resolve("repository"), web, new java.io.PrintStream(out), new java.io.PrintStream(err))
                .withSecurity(home, marketEnvironment(), dir.resolve("secdata"))
                .execute(command);
        return new Run(code, out.toString(), err.toString());
    }

    private WorkspaceBuilder.Outcome build() {
        return new WorkspaceBuilder(home.resolve("repository"), new Transport.Default())
                .withSecurity(home, Map.of(), dir.resolve("secdata"))
                .build(projectFile, List.of(), WorkspaceBuilder.Options.defaults());
    }

    private void pin() {
        final Path lockFile = workspace.resolve("nabu.lock");
        LockFile.read(lockFile).withPins(List.of(new LockFile.Pin(GROUP, signer.fingerprint()))).write(lockFile);
    }

    private void compile(final Path out, final Map<String, String> sources) throws IOException {
        final Path sourceRoot = Files.createDirectories(dir.resolve("plugin-sources"));
        final var files = new java.util.ArrayList<String>();
        for (final var source : sources.entrySet()) {
            final Path file = sourceRoot.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            files.add(file.toString());
        }
        final var arguments = new java.util.ArrayList<>(List.of("-d", out.toString(), "-classpath", System.getProperty("java.class.path"), "-proc:none"));
        arguments.addAll(files);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)), "the test plugin compiles");
    }

    private static byte[] jar(final Path classes, final String prefix, final Map<String, String> resources) throws IOException {
        final var entries = new LinkedHashMap<String, byte[]>();
        try (Stream<Path> walk = Files.walk(classes)) {
            for (final Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                final String name = classes.relativize(file).toString().replace('\\', '/');
                if (name.startsWith(prefix)) {
                    entries.put(name, Files.readAllBytes(file));
                }
            }
        }
        resources.forEach((name, text) -> entries.put(name, text.getBytes(StandardCharsets.UTF_8)));
        final var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new JarOutputStream(bytes)) {
            for (final var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** The jar and its pom, with their checksums, and (when asked) a signature of the jar by the key of the test. */
    private void publish(final String artifact, final String version, final byte[] jar, final String dependencies, final boolean signed) throws Exception {
        final String base = GROUP.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version;
        final byte[] pom = ("<project><groupId>" + GROUP + "</groupId><artifactId>" + artifact + "</artifactId><version>" + version
                + "</version>" + dependencies + "</project>").getBytes(StandardCharsets.UTF_8);
        for (final var f : Map.of(base + ".pom", pom, base + ".jar", jar).entrySet()) {
            final Path file = repo.resolve(f.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, f.getValue());
            Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"),
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(f.getValue())));
            if (signed) {
                Files.write(file.resolveSibling(file.getFileName() + ".asc"), signer.sign(f.getValue(), Instant.parse("2025-01-01T00:00:00Z")));
            }
        }
    }

    private static void deleteTree(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (final Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
