package io.github.potjerodekool.nabu.security.code;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.AnalysisResult;
import io.github.potjerodekool.nabu.security.GatePhase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlInjectionTest {

    @TempDir
    static Path dir;

    private static AnalysisResult result;

    private static final Map<String, String> STUBS = Map.of(
            "org/springframework/web/bind/annotation/RequestParam.java",
            "package org.springframework.web.bind.annotation; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface RequestParam {}",
            "org/springframework/web/bind/annotation/RequestBody.java",
            "package org.springframework.web.bind.annotation; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface RequestBody {}",
            "org/springframework/jdbc/core/JdbcTemplate.java",
            "package org.springframework.jdbc.core; public class JdbcTemplate { public void execute(String sql) {} public int update(String sql, Object... args) { return 0; } }",
            "jakarta/servlet/http/HttpServletRequest.java",
            "package jakarta.servlet.http; public interface HttpServletRequest { String getParameter(String name); }",
            "jakarta/persistence/EntityManager.java",
            "package jakarta.persistence; public interface EntityManager { Object createNativeQuery(String sql); }");

    /** Every method whose name starts with "bad" has one finding, every other method none. */
    private static final String SAMPLE = """
            package p;
            import java.sql.*;
            import jakarta.persistence.EntityManager;
            import jakarta.servlet.http.HttpServletRequest;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.web.bind.annotation.*;
            public class Sample {
                Statement s; Connection c; JdbcTemplate jdbc; EntityManager em; String kept;
                record Body(String name, int age) {}

                void badConcat(@RequestParam String name) throws SQLException { s.executeQuery("select * from t where n = '" + name + "'"); }
                void badLocal(@RequestParam String name) throws SQLException { String a = name.trim(); String q = a; c.prepareStatement(q); }
                void badBuilder(@RequestParam String name) throws SQLException {
                    StringBuilder b = new StringBuilder("select ");
                    b.append(name);
                    s.execute(b.toString());
                }
                void badFormat(@RequestParam String name) { jdbc.execute(String.format("delete from %s", name)); }
                void badFormatted(@RequestParam String name) { jdbc.execute("delete from %s".formatted(name)); }
                void badRequest(HttpServletRequest request) { em.createNativeQuery("select " + request.getParameter("x")); }
                void badBody(@RequestBody Body body) throws SQLException { s.executeQuery("select " + body.name()); }
                void badBranch(@RequestParam String name, boolean b) throws SQLException { String q = "select 1"; if (b) { q = "select " + name; } s.executeQuery(q); }
                void badLoop(@RequestParam String[] names) throws SQLException { String q = "select "; for (String n : names) { q += n; } s.executeQuery(q); }
                void badField(@RequestParam String name) throws SQLException { kept = name; s.executeQuery("select " + kept); }

                void parameter(@RequestParam String name) throws SQLException { PreparedStatement p = c.prepareStatement("select * from t where n = ?"); p.setString(1, name); p.executeQuery(); }
                void argument(@RequestParam String name) { jdbc.update("update t set n = ?", name); }
                void constant(String name) throws SQLException { s.executeQuery("select " + name); }
                void number(@RequestParam int id, @RequestParam Long other) throws SQLException { s.executeQuery("select " + id + other); }
                void parsed(@RequestParam String id) throws SQLException { s.executeQuery("select " + Integer.parseInt(id)); }
                void length(@RequestParam String id) throws SQLException { s.executeQuery("select " + id.length()); }
                void overwritten(@RequestParam String name) throws SQLException { name = "x"; s.executeQuery("select " + name); }
                void otherBuilder(@RequestParam String name) throws SQLException {
                    StringBuilder a = new StringBuilder(); StringBuilder b = new StringBuilder("select 1");
                    a.append(name);
                    s.execute(b.toString());
                }
                String elsewhere(String x) { return x; }
                void throughAnotherMethod(@RequestParam String name) throws SQLException { s.executeQuery(elsewhere(name)); }
            }
            """;

    @BeforeAll
    static void analyse() throws IOException {
        final var sources = new ArrayList<String>();
        for (final var stub : STUBS.entrySet()) {
            final var file = dir.resolve("stubs").resolve(stub.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, stub.getValue());
            sources.add(file.toString());
        }
        final var sample = dir.resolve("src/p/Sample.java");
        Files.createDirectories(sample.getParent());
        Files.writeString(sample, SAMPLE);
        final var stubClasses = dir.resolve("stub-classes");
        final var classes = dir.resolve("classes");
        final var compiler = ToolProvider.getSystemJavaCompiler();
        final var arguments = new ArrayList<>(List.of("-d", stubClasses.toString()));
        arguments.addAll(sources);
        assertEquals(0, compiler.run(null, null, null, arguments.toArray(String[]::new)));
        assertEquals(0, compiler.run(null, null, null, "-cp", stubClasses.toString(), "-d", classes.toString(), sample.toString()));
        result = new CodeAnalysis(classes, List.of(dir.resolve("src"))).analyze(new AnalysisContext(dir, GatePhase.BUILD, true));
    }

    @Test
    void theBadMethodsAreFoundAndNoOthers() {
        final var expected = new TreeSet<String>();
        Pattern.compile("void (bad\\w+)").matcher(SAMPLE).results().forEach(m -> expected.add(m.group(1)));
        final var found = new TreeSet<String>();
        result.findings().forEach(f -> found.add(f.description().replaceAll("In p\\.Sample\\.(\\w+) .*", "$1")));
        assertEquals(List.of(), result.incomplete());
        assertEquals(expected, found);
        assertEquals(expected.size(), result.findings().size());
        assertEquals(result.findings().size(), result.findings().stream().map(f -> f.fingerprint()).distinct().count());
    }

    @Test
    void aFindingNamesFileLineAndSource() {
        final var finding = result.findings().stream().filter(f -> f.description().contains(".badConcat ")).findFirst().orElseThrow();
        assertEquals("src/p/Sample.java", finding.location().path());
        assertEquals(SAMPLE.lines().toList().indexOf(SAMPLE.lines().filter(l -> l.contains("badConcat")).findFirst().orElseThrow()) + 1,
                finding.location().line());
        assertEquals("In p.Sample.badConcat the query of java.sql.Statement.executeQuery is built from @RequestParam parameter 1.", finding.description());
    }
}
