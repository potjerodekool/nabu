package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.nabu.security.supply.TestPgp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** A plugin of a project that brings a tool and the reader of its output, locked and signed as {@code nabu build} leaves it. */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the tool of the test is a shell script")
class SecurityPluginsTest {

    private static final Instant SIGNED = Instant.parse("2025-06-01T00:00:00Z");

    @TempDir
    Path dir;

    private Path home;
    private Path project;
    private Path jar;
    private TestPgp.Signer signer;
    private byte[] tool;

    @BeforeEach
    void setUp() throws Exception {
        home = Files.createDirectories(dir.resolve("home"));
        project = Files.createDirectories(dir.resolve("project"));
        signer = TestPgp.generate();
        new KeyStore(home).write(signer.fingerprint(), signer.publicKey());
        tool = zip();
        jar = plugin("""
                <plugin>
                    <id>com.acme.scanner</id>
                    <extensions>
                        <security-output-format name="acme-text" implementationClass="acme.Reader"/>
                    </extensions>
                </plugin>
                """, fragment());
        publish();
    }

    private String fragment() {
        return """
                [[tool]]
                id = "acme-scan"
                name = "Acme scanner"
                category = "secret"
                trust = "official"
                output-format = "acme-text"
                command = ["{input}"]
                [[tool.version]]
                version = "1.0"
                [[tool.version.artifact]]
                platform = "%s"
                url = "https://tools.example.org/acme.zip"
                sha256 = "%s"
                kind = "zip"
                executable = "acme"
                """.formatted(Installer.currentPlatform(), Signatures.sha256(tool));
    }

    private static byte[] zip() throws IOException {
        final var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("acme"));
            zip.write("#!/bin/sh\necho 'a key in Main.java'\n".getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private Path plugin(final String descriptor, final String toolFragment) throws IOException {
        final Path classes = Files.createDirectories(dir.resolve("classes"));
        final Path source = Files.createDirectories(dir.resolve("src/acme")).resolve("Reader.java");
        Files.writeString(source, """
                package acme;
                import io.github.potjerodekool.nabu.security.*;
                import java.nio.file.Path;
                import java.util.List;
                public class Reader implements OutputFormat {
                    public List<SecurityFinding> parse(String text, String tool, String category, Path root) {
                        if (!text.startsWith("a key")) {
                            throw new IllegalStateException("not the output of acme");
                        }
                        return List.of();
                    }
                }
                """);
        final var api = Path.of(java.net.URI.create(io.github.potjerodekool.nabu.security.OutputFormat.class.getProtectionDomain().getCodeSource().getLocation().toString()));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", api.toString(), "-d", classes.toString(), source.toString()));
        final Path result = Files.createDirectories(home.resolve("repository/com/acme/scanner/1.0")).resolve("scanner-1.0.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(result))) {
            out.putNextEntry(new JarEntry("plugin.xml"));
            out.write(descriptor.getBytes(StandardCharsets.UTF_8));
            if (toolFragment != null) {
                out.putNextEntry(new JarEntry("security-tool.toml"));
                out.write(toolFragment.getBytes(StandardCharsets.UTF_8));
            }
            out.putNextEntry(new JarEntry("acme/Reader.class"));
            out.write(Files.readAllBytes(classes.resolve("acme/Reader.class")));
        }
        return result;
    }

    /** The signature next to the jar, and the lock with its hash and the pin of its group. */
    private void publish() throws IOException {
        Files.write(jar.resolveSibling(jar.getFileName() + ".asc"), signer.sign(Files.readAllBytes(jar), SIGNED));
        Files.writeString(project.resolve("nabu.lock"), "format 2\npin com.acme " + signer.fingerprint() + "\nmodule app:plugins\ndeclared " + "0".repeat(64)
                + "\nartifact com.acme:scanner:1.0 compile " + Signatures.sha256(jar) + "\n");
    }

    private void policy(final String text) throws IOException {
        Files.writeString(project.resolve("project.toml"), text);
    }

    private String pinned() {
        return "[[security.dependencies.signature-keys]]\ngroup = \"com.acme\"\nfingerprint = \"" + signer.fingerprint() + "\"\n";
    }

    private SecurityPlugins plugins() {
        return new SecurityPlugins(project, home, Map.of());
    }

    private Trust trust() {
        return plugins().tools().keySet().iterator().next().trust();
    }

    @Test
    void aToolCountsAsVerifiedOnlyWhenThePolicyNamesTheKey() throws IOException {
        // the pin of nabu.lock is trust on first use: it says nothing about running a program without isolation
        assertEquals(Trust.UNVERIFIED, trust());
        policy(pinned());
        assertEquals(Trust.VERIFIED, trust(), "never official, whatever the plugin says");
    }

    @Test
    void theToolIsInstalledAndItsOutputReadByThePlugin() throws Exception {
        policy(pinned());
        final Fetcher fetcher = (uri, target, expected) -> {
            Files.createDirectories(target.getParent());
            Files.write(target, tool);
            return Signatures.sha256(target);
        };
        final var out = new ByteArrayOutputStream();
        final var print = new PrintStream(out, true, StandardCharsets.UTF_8);
        final int code = ToolsCommand.run(List.of("install", "acme-scan", "--project", project.toString()), print, print, home, Map.of(), fetcher,
                new LocalProcessRuntime(), Installer.currentPlatform(), SIGNED);
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        final var store = new ToolStore(home.resolve("tools"));
        assertEquals("plugin:com.acme.scanner", store.find("acme-scan").catalogKey());
        assertNull(new Revocations(store.root()).ageProblem(store.find("acme-scan"), SIGNED, 30));

        final var analysis = new ToolAnalysis("acme-scan", store, new LocalProcessRuntime()).withPlugins(plugins());
        final var result = analysis.analyze(new AnalysisContext(project, GatePhase.BUILD, true));
        assertTrue(result.isComplete(), result.incomplete().toString());

        // without the plugin nothing reads the output, and that is never a pass
        Files.delete(project.resolve("nabu.lock"));
        assertFalse(new ToolAnalysis("acme-scan", store, new LocalProcessRuntime()).withPlugins(plugins())
                .analyze(new AnalysisContext(project, GatePhase.BUILD, true)).isComplete());
    }

    @Test
    void thePolicyLimitsWhoMaySignAReader() throws IOException {
        assertNotNull(plugins().format("acme-text"));
        policy("[security.tools]\nadapter-keys = [\"" + "a".repeat(40) + "\"]\n");
        assertTrue(assertThrows(ToolException.class, () -> plugins().format("acme-text")).getMessage().contains("adapter-keys"));
        policy("[security.tools]\nadapter-keys = [\"" + signer.fingerprint() + "\"]\n");
        assertNotNull(plugins().format("acme-text"));
    }

    @Test
    void aJarThatIsNotTheSignedOneIsNotUsed() throws IOException {
        Files.write(jar.resolveSibling(jar.getFileName() + ".asc"), TestPgp.generate().sign(Files.readAllBytes(jar), SIGNED));
        assertThrows(ToolException.class, () -> plugins().tools());
        assertThrows(ToolException.class, () -> plugins().format("acme-text"));
    }

    @Test
    void aProjectWithCompilerPluginsOnlyBringsNothingAndIsNotStopped() throws IOException {
        jar = plugin("<plugin><id>com.acme.scanner</id></plugin>", null);
        Files.writeString(project.resolve("nabu.lock"), "format 2\nmodule app:plugins\ndeclared " + "0".repeat(64)
                + "\nartifact com.acme:scanner:1.0 compile " + Signatures.sha256(jar) + "\n");
        assertTrue(plugins().tools().isEmpty());
        assertNull(plugins().format("acme-text"));
    }
}
