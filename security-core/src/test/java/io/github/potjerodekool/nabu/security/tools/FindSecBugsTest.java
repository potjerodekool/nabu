package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The real SpotBugs with Find Security Bugs, from the entry of {@code security-catalog/catalog.toml}. It runs only where both files have been
 * downloaded and named by {@code -Dnabu.spotbugs.archive=<file>} and {@code -Dnabu.findsecbugs.plugin=<file>}; otherwise it is skipped.
 */
class FindSecBugsTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");

    @TempDir
    Path dir;

    private Path given(final String property) {
        final var name = System.getProperty(property);
        Assumptions.assumeTrue(name != null && Files.isRegularFile(Path.of(name)), "no file given (-D" + property + "=<file>)");
        return Path.of(name);
    }

    private ToolStore install() throws Exception {
        final var archive = given("nabu.spotbugs.archive");
        final var plugin = given("nabu.findsecbugs.plugin");
        final var catalogFile = dir.resolve("catalog.toml");
        Files.copy(Path.of("..", "security-catalog", "catalog.toml"), catalogFile);
        final var keys = Files.createDirectories(dir.resolve("keys"));
        final var publicKey = KeyFiles.generate(keys.resolve("k.key"), keys.resolve("k.pub"), dir.resolve("project"));
        Signatures.sign(catalogFile, KeyFiles.loadPrivate(keys.resolve("k.key").toString(), dir.resolve("project"), Map.of()), NOW);
        final var tool = Catalog.load(catalogFile, java.util.Set.of(publicKey)).find("findsecbugs");
        final Fetcher fetcher = (uri, target, expected) -> {
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.copy(uri.toString().endsWith(".jar") ? plugin : archive, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return Signatures.sha256(target);
        };
        final var store = new ToolStore(dir.resolve("home").resolve("tools"));
        final var installed = new Installer(store, fetcher, new LocalProcessRuntime(), Installer.currentPlatform()).install(tool, null, null, NOW);
        assertTrue(installed.healthChecked(), "SpotBugs started");
        return store;
    }

    /** A project with one module, whose classes are compiled from the given sources; a source may be left out of the classes afterwards. */
    private Path project(final String name, final Map<String, String> sources, final String... removed) throws Exception {
        final var project = Files.createDirectories(dir.resolve(name));
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n");
        final var root = Files.createDirectories(project.resolve("app/src/main/java"));
        Files.writeString(project.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\n");
        final var classes = project.resolve("app/target/nabu/classes");
        final var arguments = new ArrayList<>(List.of("-g", "-d", classes.toString()));
        for (final var source : sources.entrySet()) {
            final var file = root.resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            arguments.add(file.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        for (final var file : removed) {
            Files.delete(classes.resolve(file));
        }
        return project;
    }

    private static final Map<String, String> JAKARTA = Map.of(
            "jakarta/persistence/Query.java", "package jakarta.persistence; public interface Query {}",
            "jakarta/persistence/EntityManager.java", "package jakarta.persistence; public interface EntityManager { Query createNativeQuery(String sql); }");

    private static Map<String, String> with(final Map<String, String> more, final String path, final String source) {
        final var all = new java.util.HashMap<>(more);
        all.put(path, source);
        return all;
    }

    @Test
    void theQueriesOfJakartaAndJdbcAreFoundWithTheirFileAndAConstantQueryIsNot() throws Exception {
        final var store = install();
        final var analysis = new ToolAnalysis("findsecbugs", store, new LocalProcessRuntime());
        final var bad = project("bad", with(JAKARTA, "p/Orders.java", """
                package p;
                public class Orders {
                    void jpa(jakarta.persistence.EntityManager em, String name) { em.createNativeQuery("select " + name); }
                    void jdbc(java.sql.Statement s, String name) throws java.sql.SQLException { s.execute("select " + name); }
                }
                """));
        final var found = analysis.analyze(new AnalysisContext(bad, GatePhase.BUILD, true));
        assertTrue(found.isComplete(), found.incomplete().toString());
        final var places = found.findings().stream().map(f -> f.ruleId() + " " + f.location().path() + ":" + f.location().line()).toList();
        assertTrue(places.contains("SQL_INJECTION_JPA app/src/main/java/p/Orders.java:3"), places.toString());
        assertTrue(places.contains("SQL_INJECTION_JDBC app/src/main/java/p/Orders.java:4"), places.toString());

        final var clean = project("clean", with(JAKARTA, "p/Orders.java", """
                package p;
                public class Orders {
                    void jpa(jakarta.persistence.EntityManager em) { em.createNativeQuery("select 1"); }
                }
                """));
        final var none = analysis.analyze(new AnalysisContext(clean, GatePhase.BUILD, true));
        assertTrue(none.isComplete() && none.findings().isEmpty(), none.incomplete() + " " + none.findings());

        final var incomplete = analysis.analyze(new AnalysisContext(project("missing", Map.of(
                "p/Base.java", "package p; public class Base {}",
                "p/Sub.java", "package p; public class Sub extends Base { void f() { toString(); } }"), "p/Base.class"), GatePhase.BUILD, true));
        assertTrue(!incomplete.isComplete(), "a class that cannot be found: " + incomplete.findings());
    }
}
