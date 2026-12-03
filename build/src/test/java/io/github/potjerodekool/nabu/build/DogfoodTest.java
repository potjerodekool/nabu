package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.ArtifactFetcher;
import io.github.potjerodekool.nabu.build.resolve.DependencyResolver;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Nabu builds the {@code tools} module of this repository: its dependency (night-config) comes from Maven Central, its sources go
 * through javac, and the jar has the same classes as the jar Maven builds. It needs the network, so it only runs with
 * {@code -Dnabu.network.tests=true}.
 */
@EnabledIfSystemProperty(named = "nabu.network.tests", matches = "true")
class DogfoodTest {

    @TempDir
    Path cache;

    @Test
    void nabuBuildsTheToolsModule() throws Exception {
        final Path directory = Path.of("..", "tools").toAbsolutePath().normalize();
        final var module = Parser.parseModule(directory.resolve("module.toml"));

        final var fetcher = new ArtifactFetcher(cache, new Transport.Default(), ArtifactFetcher.Options.defaults());
        final var resolution = new DependencyResolver(fetcher, List.of(new Repository("central", "https://repo1.maven.org/maven2")))
                .resolve(module.dependencies().stream()
                        .map(d -> new DependencyResolver.Root(d.groupId(), d.artifactId(), d.version(), d.scope()))
                        .toList());
        final List<Path> classpath = resolution.artifacts().stream().map(DependencyResolver.Resolved::file).toList();
        assertTrue(classpath.size() >= 2, "night-config toml and core: " + classpath);

        final var result = new ModuleBuilder().build(module, classpath, ModuleBuilder.Options.defaults());
        assertEquals("tools-0.1.0-SNAPSHOT.jar", result.jar().getFileName().toString());

        // the classes are those that Maven builds (tools/target/classes, when it has been built)
        final Path mavenClasses = directory.resolve("target/classes");
        if (Files.isDirectory(mavenClasses)) {
            assertEquals(classNames(mavenClasses), jarClassNames(result.jar()));
        }

        // and they work: read the test project of the module with the jar
        final List<URL> urls = new ArrayList<>();
        urls.add(result.jar().toUri().toURL());
        for (final Path p : classpath) {
            urls.add(p.toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            final Object project = loader.loadClass("io.github.potjerodekool.tools.Parser")
                    .getMethod("parseProject", Path.class)
                    .invoke(null, directory.resolve("src/test/resources/project.toml"));
            final List<?> modules = (List<?>) project.getClass().getMethod("modules").invoke(project);
            assertEquals(3, modules.size());
        }
    }

    private static TreeSet<String> classNames(final Path root) throws Exception {
        try (Stream<Path> walk = Files.walk(root)) {
            return new TreeSet<>(walk.filter(p -> p.toString().endsWith(".class"))
                    .map(p -> root.relativize(p).toString().replace('\\', '/')).toList());
        }
    }

    private static TreeSet<String> jarClassNames(final Path jar) throws Exception {
        try (JarFile file = new JarFile(jar.toFile())) {
            return new TreeSet<>(Collections.list(file.entries()).stream().map(e -> e.getName()).filter(n -> n.endsWith(".class")).toList());
        }
    }
}
