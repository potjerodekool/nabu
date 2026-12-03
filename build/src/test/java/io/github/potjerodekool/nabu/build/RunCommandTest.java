package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code nabu run}: the module is built, then its main class runs with the class path of its jar and of the modules it depends on. */
class RunCommandTest {

    @TempDir
    Path dir;

    private Path ws;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() throws Exception {
        ws = Files.createDirectories(dir.resolve("ws"));
        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"core\", \"app\"]\n\n[java]\nmin = 21\n");
        write("core/module.toml", "[module]\nname = \"core\"\nversion = \"1\"\n");
        write("core/src/main/java/core/Core.java", "package core; public class Core { public static String text() { return \"core\"; } }\n");
        write("app/module.toml", "[module]\nname = \"app\"\nversion = \"1\"\nmain = \"app.App\"\n\n[dependencies]\n\"module:core\" = {}\n");
        write("app/src/main/java/app/App.java", "package app;\npublic class App {\n"
                + "  public static void main(String[] args) {\n"
                + "    System.out.println(core.Core.text() + \" \" + String.join(\",\", args));\n"
                + "    System.exit(args.length == 1 && args[0].equals(\"fail\") ? 3 : 0);\n"
                + "  }\n}\n");
    }

    private void write(final String name, final String text) throws Exception {
        final Path file = ws.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private int run(final String... args) {
        outBytes.reset();
        errBytes.reset();
        return new BuildCommand(ws, dir.resolve("cache"), new Transport.Default(), new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8)).execute(List.of(args));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void theOnlyModuleWithAMainClassRunsWithTheArgumentsAfterTheDashes() {
        assertEquals(0, run("run", "--", "a", "b"), out() + err());
        assertTrue(out().contains("core a,b"), out());
    }

    @Test
    void theExitCodeOfTheProgramIsTheExitCodeOfTheCommand() {
        assertEquals(3, run("run", "app", "--", "fail"), out() + err());
        assertTrue(out().contains("core fail"), out());
    }

    @Test
    void aModuleWithoutAMainClassIsAnError() {
        assertEquals(1, run("run", "core"), out() + err());
        assertTrue(err().contains("has no main class"), err());
    }

    @Test
    void twoModulesWithAMainClassNeedAName() throws Exception {
        write("core/module.toml", "[module]\nname = \"core\"\nversion = \"1\"\nmain = \"core.Core\"\n");
        assertEquals(1, run("run"), out() + err());
        assertTrue(err().contains("which module?"), err());
    }

    @Test
    void anUnknownModuleIsAnError() {
        assertEquals(1, run("run", "nope"), out() + err());
        assertTrue(err().contains("no module named nope"), err());
    }

    @Test
    void moreThanOneModuleNameIsACommandLineError() {
        assertEquals(2, run("run", "app", "core"), out() + err());
    }
}
