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

    private List<String> nativeArguments;

    private int run(final String... args) {
        outBytes.reset();
        errBytes.reset();
        return new BuildCommand(ws, dir.resolve("cache"), new Transport.Default(), new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8))
                .withNativeLauncher((arguments, o, e) -> {
                    nativeArguments = arguments;
                    return 0;
                }).execute(List.of(args));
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

    /** A fake native backend that writes an executable into the output directory; the content differs per call when {@code stamped}. */
    private int reproduceNative(final boolean stamped) {
        final var calls = new java.util.concurrent.atomic.AtomicInteger();
        outBytes.reset();
        errBytes.reset();
        return new BuildCommand(ws, dir.resolve("cache"), new Transport.Default(), new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8))
                .withNativeLauncher((arguments, o, e) -> {
                    final var directory = Path.of(arguments.get(arguments.indexOf("-d") + 1));
                    try {
                        Files.createDirectories(directory);
                        assertEquals(false, Files.exists(directory.resolve("app")), "each build starts in an empty directory");
                        Files.writeString(directory.resolve("app"), "program " + (stamped ? calls.incrementAndGet() : 0));
                    } catch (final java.io.IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                    return 0;
                }).execute(List.of("reproduce", "--native", "app"));
    }

    @Test
    void reproduceNativeMakesTheExecutableTwiceAndCompares() {
        assertEquals(0, reproduceNative(false), out() + err());
        assertTrue(out().contains("app (native): reproducible (two builds gave the same 9 bytes)"), out());
        final var executable = ws.resolve("app/target/nabu/native/app");
        final var same = io.github.potjerodekool.nabu.security.supply.Reproducibility.ofNative(ws, "app", executable);
        assertEquals(io.github.potjerodekool.nabu.security.supply.Reproducibility.Status.REPRODUCIBLE, same.status(), same.message());
        try {
            final var provenance = io.github.potjerodekool.nabu.security.supply.Provenance.write(ws, "app", "1", java.time.Instant.now(), java.util.Map.of());
            assertTrue(Files.readString(provenance).contains("reproducible: two native builds gave the same bytes"), Files.readString(provenance));
            // another executable than the checked one says nothing
            Files.writeString(executable, "changed");
            assertEquals(io.github.potjerodekool.nabu.security.supply.Reproducibility.Status.STALE,
                    io.github.potjerodekool.nabu.security.supply.Reproducibility.ofNative(ws, "app", executable).status());
        } catch (final java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertEquals(1, reproduceNative(true), out() + err());
        assertTrue(out().contains("app (native): NOT reproducible:") && out().contains("first difference at offset 8"), out());
    }

    @Test
    void theNativeOptionIsForReproduceOnly() {
        assertEquals(2, run("build", "--native"), out() + err());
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

    @Test
    void nativeGivesTheClassPathTheNameTheDirectoryAndTheMainClassToTheBackend() {
        assertEquals(0, run("native", "--", "--opt", "NONE"), out() + err());
        final List<String> a = nativeArguments;
        assertEquals("--class-path", a.get(0));
        final String[] path = a.get(1).split(java.io.File.pathSeparator);
        assertTrue(path[0].endsWith("app-1.jar"), a.get(1));
        assertTrue(path[1].endsWith("core-1.jar"), a.get(1));
        assertEquals(List.of("-o", "app", "-d"), a.subList(2, 5));
        assertTrue(a.get(5).replace(java.io.File.separatorChar, '/').endsWith("app/target/nabu/native"), a.get(5));
        assertEquals(List.of("--opt", "NONE", "app.App"), a.subList(6, 9));
        assertEquals(9, a.size());
    }

    @Test
    void theNativeTableAddsItsOptionsAndExcludesBeforeTheOnesOnTheCommandLine() throws Exception {
        write("app/module.toml", "[module]\nname = \"app\"\nversion = \"1\"\nmain = \"app.App\"\n\n[dependencies]\n\"module:core\" = {}\n\n"
                + "[native]\noptions = [\"--gc\", \"BOEHM\"]\nexclude = [\"x.Y\", \"z.\"]\n");
        assertEquals(0, run("native", "--", "--opt", "NONE"), out() + err());
        final List<String> a = nativeArguments;
        assertEquals(List.of("--gc", "BOEHM", "--exclude", "x.Y,z.", "--opt", "NONE", "app.App"), a.subList(a.indexOf("-d") + 2, a.size()));
    }

    @Test
    void nativeWithoutTheBackendSaysHowToInstallIt() {
        final var command = new BuildCommand(ws, dir.resolve("cache"), new Transport.Default(), new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(1, command.execute(List.of("native")));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("nabu self-update --native"), errBytes.toString(StandardCharsets.UTF_8));
    }
}
