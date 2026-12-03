package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Parser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Annotation processors named in {@code [annotation-processors]}: a real processor is built here, published in a repository of files,
 * and a module uses it. The processor writes the class {@code gen.Generated}, which the module uses.
 */
class AnnotationProcessorTest {

    @TempDir
    Path dir;

    private Path repo;
    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(dir.resolve("repo"));
        ws = Files.createDirectories(dir.resolve("ws"));

        // the processor, built by the module builder itself, and put in the repository as proc:proc:1
        final Path procDirectory = Files.createDirectories(dir.resolve("proc-source"));
        Files.writeString(procDirectory.resolve("module.toml"), "[module]\nname = \"proc\"\nversion = \"1\"\n");
        final Path source = procDirectory.resolve("src/main/java/proc/Gen.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                package proc;

                import java.io.IOException;
                import java.io.Writer;
                import java.util.Set;
                import javax.annotation.processing.AbstractProcessor;
                import javax.annotation.processing.RoundEnvironment;
                import javax.annotation.processing.SupportedAnnotationTypes;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.TypeElement;

                @SupportedAnnotationTypes("*")
                public class Gen extends AbstractProcessor {
                    private boolean done;

                    @Override
                    public SourceVersion getSupportedSourceVersion() {
                        return SourceVersion.latestSupported();
                    }

                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                        if (!done) {
                            done = true;
                            try (Writer w = processingEnv.getFiler().createSourceFile("gen.Generated").openWriter()) {
                                w.write("package gen; public class Generated { public static String text() { return \\"generated\\"; } }");
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }
                        }
                        return false;
                    }
                }
                """);
        final Path services = procDirectory.resolve("src/main/resources/META-INF/services/javax.annotation.processing.Processor");
        Files.createDirectories(services.getParent());
        Files.writeString(services, "proc.Gen\n");
        final var built = new ModuleBuilder().build(Parser.parseModule(procDirectory.resolve("module.toml")), List.of(), ModuleBuilder.Options.defaults());
        final Path artifact = repo.resolve("proc/proc/1");
        Files.createDirectories(artifact);
        Files.copy(built.jar(), artifact.resolve("proc-1.jar"));
        Files.writeString(artifact.resolve("proc-1.pom"), "<project><groupId>proc</groupId><artifactId>proc</artifactId><version>1</version></project>");
        for (final String name : List.of("proc-1.jar", "proc-1.pom")) {
            Files.writeString(artifact.resolve(name + ".sha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact.resolve(name)))));
        }

        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n\n[java]\nmin = 21\n\n[repositories]\nlocal = \"" + repo.toUri() + "\"\n");
        Files.createDirectories(ws.resolve("app/src/main/java/app"));
        Files.writeString(ws.resolve("app/src/main/java/app/App.java"), "package app;\npublic class App { public static String text() { return gen.Generated.text(); } }\n");
    }

    private void module(final String toml) throws Exception {
        Files.writeString(ws.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\n\n" + toml);
    }

    private WorkspaceBuilder builder() {
        return new WorkspaceBuilder(dir.resolve("cache"), new Transport.Default());
    }

    @Test
    void aProcessorOnTheProcessorPathGeneratesASourceThatTheModuleUses() throws Exception {
        module("[annotation-processors]\n\"proc:proc\" = { version = \"1\" }\n");
        final var outcome = builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        assertEquals(WorkspaceBuilder.Status.BUILT, outcome.modules().get(0).status());
        try (URLClassLoader loader = new URLClassLoader(new URL[]{outcome.modules().get(0).jar().toUri().toURL()})) {
            assertEquals("generated", loader.loadClass("app.App").getMethod("text").invoke(null));
        }
        assertTrue(Files.isRegularFile(ws.resolve("app/target/nabu/generated-sources/gen/Generated.java")));
        final String lock = Files.readString(ws.resolve("nabu.lock"));
        assertTrue(lock.contains("module app:processors"), lock);
        assertTrue(lock.contains("artifact proc:proc:1"), lock);
    }

    @Test
    void aModuleWithNabuSourcesCanUseAProcessorToo() throws Exception {
        Files.delete(ws.resolve("app/src/main/java/app/App.java"));
        Files.createDirectories(ws.resolve("app/src/main/nabu/app"));
        Files.writeString(ws.resolve("app/src/main/nabu/app/App.nabu"),
                "package app;\n\npublic class App {\n\n    public static fun text(): java.lang.String {\n        return gen.Generated.text();\n    }\n}\n");
        module("[annotation-processors]\n\"proc:proc\" = { version = \"1\" }\n");
        final var outcome = builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        try (URLClassLoader loader = new URLClassLoader(new URL[]{outcome.modules().get(0).jar().toUri().toURL()})) {
            assertEquals("generated", loader.loadClass("app.App").getMethod("text").invoke(null));
        }
    }

    @Test
    void withoutTheTableNoProcessorRunsEvenWhenOneIsOnTheClassPath() throws Exception {
        module("[dependencies]\n\"proc:proc\" = { version = \"1\" }\n");
        final var e = assertThrows(BuildException.class, () -> builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("gen"), e.getMessage());
    }

    @Test
    void theLockHasTheProcessorsAndLockedBuildsUseIt() throws Exception {
        module("[annotation-processors]\n\"proc:proc\" = { version = \"1\" }\n");
        builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        final var locked = builder().build(ws.resolve("project.toml"), List.of(), new WorkspaceBuilder.Options(true, false, true, null));
        assertEquals(WorkspaceBuilder.Status.UP_TO_DATE, locked.modules().get(0).status());
        assertFalse(locked.lockWritten());
    }

    @Test
    void anotherProcessorVersionIsNotWhatTheLockHas() throws Exception {
        module("[annotation-processors]\n\"proc:proc\" = { version = \"1\" }\n");
        builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        module("[annotation-processors]\n\"proc:proc\" = { version = \"2\" }\n");
        final var e = assertThrows(BuildException.class, () -> builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("out of date"), e.getMessage());
    }

    @Test
    void aNabuModuleDoesNotRunAProcessorThatIsOnlyOnTheClassPath() throws Exception {
        Files.delete(ws.resolve("app/src/main/java/app/App.java"));
        Files.createDirectories(ws.resolve("app/src/main/nabu/app"));
        Files.writeString(ws.resolve("app/src/main/nabu/app/App.nabu"),
                "package app;\n\npublic class App {\n\n    public static fun text(): java.lang.String {\n        return gen.Generated.text();\n    }\n}\n");
        module("[dependencies]\n\"proc:proc\" = { version = \"1\" }\n");
        final var e = assertThrows(BuildException.class, () -> builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("gen"), e.getMessage());
        assertFalse(Files.exists(ws.resolve("app/target/nabu/classes/gen/Generated.java")), "the processor did not write its source");
    }

    @Test
    void aModuleWithJavaAndNabuSourcesGetsTheProcessorToo() throws Exception {
        module("[annotation-processors]\n\"proc:proc\" = { version = \"1\" }\n");
        final Path nabu = ws.resolve("app/src/main/nabu/b/Dog.nabu");
        Files.createDirectories(nabu.getParent());
        Files.writeString(nabu, "package b;\n\npublic class Dog {\n\n    public static fun talk(): java.lang.String {\n        return gen.Generated.text();\n    }\n}\n");
        final var outcome = builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        try (URLClassLoader loader = new URLClassLoader(new URL[]{outcome.modules().get(0).jar().toUri().toURL()})) {
            assertEquals("generated", loader.loadClass("app.App").getMethod("text").invoke(null));
            assertEquals("generated", loader.loadClass("b.Dog").getMethod("talk").invoke(null));
        }
        assertTrue(Files.isRegularFile(ws.resolve("app/target/nabu/generated-sources/gen/Generated.java")));
        try (var zip = new java.util.zip.ZipFile(outcome.modules().get(0).jar().toFile())) {
            assertNull(zip.getEntry("gen/Generated.java"), "the generated source is not in the jar");
            assertNotNull(zip.getEntry("gen/Generated.class"));
        }
    }

    @Test
    void aProcessorWithoutAVersionThatNothingManagesIsAnError() throws Exception {
        module("[annotation-processors]\n\"proc:proc\" = {}\n");
        final var e = assertThrows(BuildException.class, () -> builder().build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("proc:proc"), e.getMessage());
    }
}
