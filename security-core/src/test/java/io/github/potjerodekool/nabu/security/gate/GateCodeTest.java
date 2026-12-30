package io.github.potjerodekool.nabu.security.gate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The gates and the analysis of the code. */
class GateCodeTest {

    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    @TempDir
    Path dir;

    private static final String QUERY = """
            import java.sql.*;
            public class Orders {
                void find(javax.servlet.http.HttpServletRequest request, Statement s) throws SQLException {
                    s.executeQuery("select " + request.getParameter("id"));
                }
            }
            """;

    private Path project(final String security, final boolean compiled) throws IOException {
        final var project = dir.resolve("project");
        final var sources = project.resolve("app/src/main/java");
        Files.createDirectories(sources);
        Files.writeString(project.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n\n[security]\n" + security);
        Files.writeString(project.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\n");
        Files.writeString(project.resolve("nabu.lock"), "# Written by nabu build.\n\nformat 3\n\nmodule app -\n");
        final var request = dir.resolve("stubs/javax/servlet/http/HttpServletRequest.java");
        Files.createDirectories(request.getParent());
        Files.writeString(request, "package javax.servlet.http; public interface HttpServletRequest { String getParameter(String name); }");
        Files.writeString(sources.resolve("Orders.java"), QUERY);
        if (compiled) {
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", project.resolve("app/target/nabu/classes").toString(),
                    sources.resolve("Orders.java").toString(), request.toString()));
        }
        return project;
    }

    private static final String NO_SCAN = "[security.analysis]\ndependency-scan = false\n";

    private BuildGate.Result gate(final Path project) {
        return BuildGate.run(project, null, io.github.potjerodekool.nabu.security.GatePhase.BUILD, dir.resolve("home"), Map.of(), null, "0.1.0", NOW);
    }

    private static String reasons(final BuildGate.Result result) {
        return String.join("\n", result.judgement().gate().reasons());
    }

    @Test
    void aQueryBuiltFromInputBlocksTheGate() throws IOException {
        final var result = gate(project(NO_SCAN, true));
        assertTrue(result.blocks() && reasons(result).contains("app/src/main/java/Orders.java"), reasons(result));
        assertTrue(reasons(result).contains("rule nabu.sql-injection, "), reasons(result));
    }

    @Test
    void anExceptionAcceptsTheFindingAndAnOrdinaryBuildDoesNotLook() throws IOException {
        final var project = project(NO_SCAN, true);
        final var found = gate(project);
        final var fingerprint = found.judgement().findings().getFirst().fingerprint();
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")) + """
                [[security.exceptions]]
                fingerprint = "%s"
                reason = "test"
                owner = "me"
                scope = "module:app"
                expires = 2027-01-30
                """.formatted(fingerprint));
        final var accepted = gate(project);
        assertTrue(!accepted.blocks(), reasons(accepted));
        final var build = BuildGate.runForBuild(project, null, dir.resolve("home"), Map.of(), null, "0.1.0", NOW);
        assertTrue(!build.blocks() && build.judgement().findings().isEmpty(), reasons(build));
        assertTrue(reasons(build).contains("not run by this build: the analysis of the code"), reasons(build));
        assertTrue(!reasons(build).contains("unused") && !Pattern.compile("matches no finding").matcher(reasons(build)).find(), reasons(build));
    }

    @Test
    void sourcesWithoutClassesAreIncompleteAndTheAnalysisCanBeSwitchedOff() throws IOException {
        final var project = project(NO_SCAN, false);
        final var result = gate(project);
        assertTrue(result.blocks() && reasons(result).contains("there are no classes to analyse"), reasons(result));
        Files.writeString(project.resolve("project.toml"), Files.readString(project.resolve("project.toml")) + "code = false\n");
        assertTrue(!gate(project).blocks());
    }
}
