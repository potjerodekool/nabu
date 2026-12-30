package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.WorkspaceBuilder.Status;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.supply.KeyStore;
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
