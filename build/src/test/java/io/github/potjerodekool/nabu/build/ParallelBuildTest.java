package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.WorkspaceBuilder.Status;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Modules that do not depend on each other are compiled at the same time ({@code --jobs}); the result is what one by one gives.
 * a, b and c are independent, e uses a and b, f uses e and c.
 */
class ParallelBuildTest {

    @TempDir
    Path dir;

    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        ws = Files.createDirectories(dir.resolve("ws"));
        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"a\", \"b\", \"c\", \"e\", \"f\"]\n\n[java]\nmin = 21\n");
        module("a", "", "public class A { public static String text() { return \"a\"; } }");
        module("b", "", "public class B { public static String text() { return \"b\"; } }");
        module("c", "", "public class C { public static String text() { return \"c\"; } }");
        module("e", "[dependencies]\n\"module:a\" = {}\n\"module:b\" = {}\n", "public class E { public static String text() { return a.A.text() + b.B.text(); } }");
        module("f", "[dependencies]\n\"module:e\" = {}\n\"module:c\" = {}\n",
                "public class F { public static String text() { return e.E.text() + c.C.text(); } }");
    }

    private void module(final String name, final String toml, final String code) throws IOException {
        Files.createDirectories(ws.resolve(name));
        Files.writeString(ws.resolve(name).resolve("module.toml"), "[module]\nname = \"" + name + "\"\nversion = \"1\"\n\n" + toml);
        final Path source = ws.resolve(name).resolve("src/main/java").resolve(name).resolve(name.toUpperCase() + ".java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "package " + name + "; " + code + "\n");
    }

    private WorkspaceBuilder.Outcome build(final int jobs) {
        return new WorkspaceBuilder(dir.resolve("cache"), new Transport.Default())
                .build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults().withJobs(jobs));
    }

    private static Map<String, Status> statuses(final WorkspaceBuilder.Outcome outcome) {
        return outcome.modules().stream().collect(Collectors.toMap(WorkspaceBuilder.ModuleOutcome::module, WorkspaceBuilder.ModuleOutcome::status,
                (x, y) -> x, java.util.LinkedHashMap::new));
    }

    @Test
    void theResultIsTheSameAsOneByOne() {
        final var one = build(1);
        assertEquals(List.of("a", "b", "c", "e", "f"), one.modules().stream().map(WorkspaceBuilder.ModuleOutcome::module).toList());
        assertTrue(statuses(one).values().stream().allMatch(s -> s == Status.BUILT));
        for (final int jobs : new int[]{2, 4, 8}) {
            final var again = build(jobs);
            assertEquals(List.of("a", "b", "c", "e", "f"), again.modules().stream().map(WorkspaceBuilder.ModuleOutcome::module).toList(), "jobs " + jobs);
            assertEquals(one.runPaths().keySet(), again.runPaths().keySet());
            assertEquals(one.runPaths().get("f").stream().map(p -> p.getFileName().toString()).toList(),
                    again.runPaths().get("f").stream().map(p -> p.getFileName().toString()).toList(), "jobs " + jobs);
        }
    }

    @Test
    void aModuleSeesWhatItsModulesOffer() throws Exception {
        final var outcome = build(4);
        final List<String> path = outcome.runPaths().get("f").stream().map(p -> p.getFileName().toString()).toList();
        assertEquals(List.of("f-1.jar", "e-1.jar", "a-1.jar", "b-1.jar", "c-1.jar"), path);
        // the second build finds everything up to date, also when done in parallel
        assertTrue(statuses(build(4)).values().stream().allMatch(s -> s == Status.UP_TO_DATE));
    }

    @Test
    void theFailureThatStartedItIsReportedAndWhatDependsOnItIsNotBuilt() throws Exception {
        Files.writeString(ws.resolve("b/src/main/java/b/B.java"), "package b; public class B { int x = \"not an int\"; }\n");
        for (final int jobs : new int[]{1, 4}) {
            final BuildException e = assertThrows(BuildException.class, () -> build(jobs), "jobs " + jobs);
            assertTrue(e.getMessage().contains("b"), e.getMessage());
            assertFalse(e.getMessage().contains("another module failed"), e.getMessage());
            assertFalse(Files.exists(ws.resolve("e/target/nabu/e-1.jar")), "e depends on b: not built (jobs " + jobs + ")");
            assertFalse(Files.exists(ws.resolve("f/target/nabu/f-1.jar")), "f depends on e: not built (jobs " + jobs + ")");
        }
    }
}
