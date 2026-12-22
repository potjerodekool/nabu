package io.github.potjerodekool.nabu.security.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityCommandTest {

    @TempDir
    Path dir;

    private record Result(int code, String out, String err) {
    }

    private Result run(final List<String> args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = SecurityCommand.run(args, new PrintStream(out), new PrintStream(err), dir.resolve("home"), Map.of());
        return new Result(code, out.toString(), err.toString());
    }

    @Test
    void configEffectiveShowsTheSettingsAndWhereTheyComeFrom() {
        write(dir.resolve("project"), "project.toml", "[security]\nprofile = \"strict\"\n");
        final var result = run(List.of("config", "effective", "--project", dir.resolve("project").toString()));
        assertEquals(0, result.code());
        assertTrue(result.out().contains("profile = strict"), result.out());
        assertTrue(result.out().contains("project.toml:2)"), result.out());
        assertTrue(result.out().contains("# Nabu defaults"), result.out());
    }

    @Test
    void aPolicyThatCannotBeUsedIsExitCodeOneWithTheReason() {
        write(dir.resolve("home"), "org-policy.toml", "[security]\nformat = 1\nprofile = \"strict\"\n");
        write(dir.resolve("project"), "project.toml", "[security]\nprofile = \"basic\"\n");
        final var result = run(List.of("config", "effective", "--project", dir.resolve("project").toString()));
        assertEquals(1, result.code());
        assertTrue(result.err().contains("weaker than strict"), result.err());
    }

    @Test
    void theVersionComesFromTheLauncherBeforeTheManifestAndUnknownIsNeverAVersion() {
        assertEquals("0.1.0-rc8", SecurityCommand.resolveVersion("0.1.0-rc8", null));
        assertEquals("0.1.0-rc8", SecurityCommand.resolveVersion("0.1.0-rc8", "0.0.1"));
        assertEquals("0.0.1", SecurityCommand.resolveVersion(null, "0.0.1"));
        assertEquals("0.0.1", SecurityCommand.resolveVersion("unknown", "0.0.1"), "the launcher says unknown when it does not know");
        assertEquals("unknown", SecurityCommand.resolveVersion(" ", null));
        assertEquals("unknown", SecurityCommand.resolveVersion(null, ""));
    }

    @Test
    void unknownCommandsAndOptionsAreExitCodeTwo() {
        assertEquals(2, run(List.of()).code());
        assertEquals(2, run(List.of("frobnicate")).code());
        assertEquals(2, run(List.of("config", "effective", "--bogus")).code());
        assertEquals(0, run(List.of("--help")).code());
    }
}
