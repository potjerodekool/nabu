package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.ArtifactFetcher;
import io.github.potjerodekool.nabu.build.resolve.DependencyResolver;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.MutableProject;
import io.github.potjerodekool.tools.model.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The dependencies of petstore-demo (Spring Boot 4.1, JPA with Hibernate, springdoc, H2: 121 jars on the class path) resolved by Nabu must be
 * the ones that Maven puts on the class path, in the same order. {@code src/test/resources/petstore/maven-classpath.txt} is the output of
 * {@code mvn dependency:build-classpath -Dmdep.includeScope=runtime} in petstore-demo, as group:artifact:version; the versions are pinned
 * (the Spring Boot BOM 4.1.0), so the answer does not change. Needs the network: {@code -Dnabu.network.tests=true}.
 */
@EnabledIfSystemProperty(named = "nabu.network.tests", matches = "true")
class PetstoreResolutionTest {

    @TempDir
    Path cache;

    @Test
    void nabuResolvesThePetstoreAsMavenDoes() throws Exception {
        final var module = Parser.parseModule(Path.of("src/test/resources/petstore/module.toml").toAbsolutePath());
        final var fetcher = new ArtifactFetcher(System.getProperty("nabu.test.cache") != null ? Path.of(System.getProperty("nabu.test.cache")) : cache, new Transport.Default(), ArtifactFetcher.Options.defaults());
        final var resolver = new DependencyResolver(fetcher, List.of(new Repository("central", "https://repo1.maven.org/maven2")));
        final var roots = module.dependencies().stream()
                .map(d -> new DependencyResolver.Root(d.groupId(), d.artifactId(), d.version(), d.scope()))
                .toList();

        final var resolution = resolver.resolve(roots, WorkspaceBuilder.management(module, new MutableProject()));

        final List<String> actual = new ArrayList<>();
        for (final var a : resolution.artifacts()) {
            if (a.file() != null && (a.scope().equals("compile") || a.scope().equals("runtime"))) {
                final var c = a.coordinates();
                actual.add(c.groupId() + ":" + c.artifactId() + ":" + c.version() + (c.classifier() != null ? ":" + c.classifier() : ""));
            }
        }
        final List<String> expected = Files.readAllLines(Path.of("src/test/resources/petstore/maven-classpath.txt")).stream()
                .filter(l -> !l.isBlank()).toList();

        final var onlyNabu = new TreeSet<>(actual);
        onlyNabu.removeAll(expected);
        final var onlyMaven = new TreeSet<>(expected);
        onlyMaven.removeAll(actual);
        assertEquals(List.of(), List.copyOf(onlyNabu), "only in the result of Nabu");
        assertEquals(List.of(), List.copyOf(onlyMaven), "only in the result of Maven");
        if (!expected.equals(actual)) {
            int i = 0;
            while (expected.get(i).equals(actual.get(i))) {
                i++;
            }
            fail("the same artifacts, in another order: the first difference is at position " + i + "\n  maven: "
                    + expected.subList(Math.max(0, i - 2), Math.min(expected.size(), i + 6)) + "\n  nabu:  "
                    + actual.subList(Math.max(0, i - 2), Math.min(actual.size(), i + 6)));
        }
    }
}
