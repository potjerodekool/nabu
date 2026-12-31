package io.github.potjerodekool.nabu.security.remediation;

import io.github.potjerodekool.nabu.security.osv.OsvStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FixCommandTest {

    private static final String MODULE = """
            [module]
            name = "com.example.core"
            version = "1.0.0"

            [dependencies]
            # kept as it is
            "org.example:direct" = { version = "1.0.0" }
            "org.example:big" = { version = "1.5", scope = "runtime" }
            "org.example:managed" = {}
            "org.example:clean" = { version = "1.0" }
            """;

    private static final String PROJECT = """
            [workspace]
            members = ["core"]

            [dependency-management]
            "org.example:managed" = { version = "2.0.0" }
            """;

    @TempDir
    Path dir;

    private Path project;
    private Path module;

    private record Out(int code, String out, String err) {
    }

    @BeforeEach
    void setUp() throws Exception {
        project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("project.toml"), PROJECT);
        module = Files.createDirectories(project.resolve("core")).resolve("module.toml");
        Files.writeString(module, MODULE);
        final var sha = "a".repeat(64);
        Files.writeString(project.resolve("nabu.lock"), "format 3\n\nmodule com.example.core\ndeclared " + sha + "\n"
                + artifact("org.example:direct:1.0.0", "module")
                + artifact("org.example:big:1.5", "module")
                + artifact("org.example:managed:2.0.0", "module")
                + artifact("org.example:clean:1.0", "module")
                + artifact("org.example:deep:3.0", "org.example:direct:1.0.0"));
        // the fix of the first advisory of direct is affected by the second
        advisory("A-1", "org.example:direct", "0", "1.0.1");
        advisory("A-2", "org.example:direct", "1.0.1", "1.0.3");
        advisory("B-1", "org.example:big", "0", "2.0");
        advisory("M-1", "org.example:managed", "0", "2.1.0");
        advisory("D-1", "org.example:deep", "0", "3.1");
        new OsvStore(dir.resolve("home").resolve("security").resolve("osv")).importOsv(dir.resolve("records"), "fixture", "", Instant.parse("2026-12-30T10:00:00Z"));
    }

    private static String artifact(final String coordinates, final String by) {
        return "artifact " + coordinates + " compile " + "1".repeat(64) + "\n  by " + by + "\n";
    }

    private void advisory(final String id, final String name, final String introduced, final String fixed) throws Exception {
        final var record = Files.createDirectories(dir.resolve("records")).resolve(id + ".json");
        Files.writeString(record, "{\"id\":\"" + id + "\",\"affected\":[{\"package\":{\"ecosystem\":\"Maven\",\"name\":\"" + name + "\"},\"ranges\":[{\"type\":"
                + "\"ECOSYSTEM\",\"events\":[{\"introduced\":\"" + introduced + "\"},{\"fixed\":\"" + fixed + "\"}]}]}]}");
    }

    private Out fix(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final var all = new ArrayList<>(List.of(args));
        all.addAll(List.of("--project", project.toString()));
        final int code = FixCommand.run(all, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), Map.of());
        return new Out(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void thePlanSaysWhatCanBeChangedAndWhatNotAndChangesNothing() throws Exception {
        final var plan = fix();
        assertEquals(0, plan.code(), plan.err());
        assertTrue(plan.out().contains("org.example:direct 1.0.0 -> 1.0.3 (patch; A-1)"), plan.out());
        assertTrue(plan.out().contains("org.example:big 1.5 -> 2.0 (major; B-1)"), plan.out());
        assertTrue(plan.out().contains("project.toml:5  org.example:managed 2.0.0 -> 2.1.0 (minor; M-1)"), plan.out());
        assertTrue(plan.out().contains("org.example:deep 3.0 (D-1): needs 3.1 or later; it is not a dependency of the module itself, it comes with org.example:direct"),
                plan.out());
        assertEquals(MODULE, Files.readString(module));
        assertEquals(PROJECT, Files.readString(project.resolve("project.toml")));
    }

    @Test
    void applyWritesPatchAndMinorVersionsAndRestorePutsThemBack() throws Exception {
        final var lock = Files.readString(project.resolve("nabu.lock"));
        final var applied = fix("--apply");
        assertEquals(0, applied.code(), applied.err());
        assertTrue(applied.out().contains("a major version needs --major"), applied.out());
        assertEquals(MODULE.replace("\"1.0.0\" }", "\"1.0.3\" }"), Files.readString(module));
        assertEquals(PROJECT.replace("2.0.0", "2.1.0"), Files.readString(project.resolve("project.toml")));

        Files.writeString(project.resolve("nabu.lock"), "written by the build");
        assertEquals(0, fix("--restore").code());
        assertEquals(MODULE, Files.readString(module));
        assertEquals(PROJECT, Files.readString(project.resolve("project.toml")));
        assertEquals(lock, Files.readString(project.resolve("nabu.lock")));
        assertEquals(1, fix("--restore").code());
    }

    @Test
    void aMajorVersionIsAppliedWhenAsked() throws Exception {
        assertEquals(0, fix("--apply", "--major").code());
        assertTrue(Files.readString(module).contains("\"org.example:big\" = { version = \"2.0\", scope = \"runtime\" }"));
    }

    @Test
    void autoAppliesNothingUnlessThePolicyAllowsItAndThenPatchVersionsOnly() throws Exception {
        final var none = fix("--apply", "--auto");
        assertEquals(FixCommand.NOTHING_TO_APPLY, none.code(), none.out());
        assertEquals(MODULE, Files.readString(module));

        Files.writeString(project.resolve("project.toml"), PROJECT + "\n[security.remediation]\nauto = \"patch\"\n");
        final var patch = fix("--apply", "--auto");
        assertEquals(0, patch.code(), patch.err());
        assertEquals(MODULE.replace("\"1.0.0\" }", "\"1.0.3\" }"), Files.readString(module));
        assertTrue(Files.readString(project.resolve("project.toml")).contains("\"2.0.0\""), "a minor version is not applied");
    }

    @Test
    void theCommandLineAndMissingDataAreSaid() {
        assertEquals(2, fix("--apply", "--plan").code());
        assertEquals(2, fix("--major").code());
        assertEquals(2, fix("--bogus").code());
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        assertEquals(1, FixCommand.run(List.of("--project", project.toString()), new PrintStream(out), new PrintStream(err, true), dir.resolve("empty"), Map.of()));
        assertTrue(err.toString().contains("nabu security update"), err.toString());
    }
}
