package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The same program gives the same executable (#289): built twice, by two JVMs or twice by one, into other directories, the two files are equal byte for byte, without and
 * with debug information, and with one profile (PGO). Two machines are compared by CI
 * ({@code native-reproducible.yml}); what two toolchain versions give is not shown.
 */
class ReproducibleNativeImageIT {

    private static final String PROGRAM = """
            import java.util.*;
            import java.util.concurrent.*;
            import java.util.stream.*;

            public class Main {
                record P(String name, int age) {}
                public static void main(String[] args) throws Exception {
                    var byAge = Stream.of("an", "bo", "cy").map(n -> new P(n, n.length() * 10)).collect(Collectors.groupingBy(P::age, TreeMap::new, Collectors.toList()));
                    System.out.println(byAge.keySet());
                    try (var pool = Executors.newFixedThreadPool(2)) {
                        System.out.println(pool.submit(() -> IntStream.range(0, 100).sum()).get());
                    }
                    System.out.println(String.format(Locale.ROOT, "%.2f", Math.PI));   // whatever the language of the machine
                }
            }
            """;

    @TempDir
    Path dir;

    @Test
    void twoBuildsGiveTheSameBytes() throws Exception {
        keep("plain", compare("plain"));
    }

    @Test
    void twoBuildsWithDebugInformationGiveTheSameBytes() throws Exception {
        keep("debug", compare("debug", "-g"));
    }

    /** One profile of one training run: two runs need not count the same, so what a new training gives is not compared. */
    @Test
    void twoBuildsWithOneProfileGiveTheSameBytes() throws Exception {
        final String profdata = NativeImage.findProfdata();
        assumeTrue(profdata != null, "llvm-profdata is not installed");
        final Path instrumented = dir.resolve("instrumented");
        build(compile(), instrumented, "--pgo", "instrument");
        final Path raw = dir.resolve("instrumented.profraw");
        assertTrue(Files.size(raw) > 0, "the training run wrote no profile");
        final Path profile = dir.resolve("training.profdata");
        run(List.of(profdata, "merge", raw.toString(), "-o", profile.toString()), dir.resolve("merge.log"));
        compare("profile", "--pgo", profile.toString());
    }

    /** As a daemon or a build tool does: nothing that the first build leaves behind may change the second. */
    @Test
    void twoBuildsInOneJvmGiveTheSameBytes() throws Exception {
        final Path classes = compile();
        final byte[] first = buildHere(classes, dir.resolve("here-a"));
        final byte[] second = buildHere(classes, dir.resolve("here-b"));
        final int at = Arrays.mismatch(first, second);
        assertEquals(-1, at, "the executables differ from offset " + at + " (" + first.length + " and " + second.length + " bytes)");
    }

    private byte[] buildHere(final Path classes, final Path output) throws IOException {
        final var log = new ByteArrayOutputStream();
        final var stream = new PrintStream(log, true, StandardCharsets.UTF_8);
        final int result = NativeImage.run(List.of("--class-path", classes.toString(), "-o", "program", "-d", output.toString(), "Main"), stream, stream);
        assertEquals(0, result, () -> log.toString(StandardCharsets.UTF_8));
        final Path windows = output.resolve("program.exe");
        return Files.readAllBytes(Files.isRegularFile(windows) ? windows : output.resolve("program"));
    }

    private Path compile() throws IOException {
        final Path classes = Files.createDirectories(dir.resolve("classes"));
        final Path source = dir.resolve("Main.java");
        Files.writeString(source, PROGRAM);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString()));
        return classes;
    }

    /** Leaves the executable and what it was built with in {@code target/reproducible}, where CI takes them to compare the builds of two machines. */
    private void keep(final String name, final Path output) throws IOException {
        final Path kept = Files.createDirectories(Path.of("target", "reproducible"));
        final Path windows = output.resolve("program.exe");
        Files.copy(Files.isRegularFile(windows) ? windows : output.resolve("program"), kept.resolve(name), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(output.resolve("program.build.json"), kept.resolve(name + ".build.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    private Path compare(final String name, final String... options) throws Exception {
        final Path classes = compile();
        final byte[] first = build(classes, dir.resolve(name + "-a"), options);
        final byte[] second = build(classes, dir.resolve(name + "-with-a-longer-directory-name"), options);
        final int at = Arrays.mismatch(first, second);
        assertEquals(-1, at, "the executables differ from offset " + at + " (" + first.length + " and " + second.length + " bytes)");
        return dir.resolve(name + "-a");
    }

    /**
     * Builds in a new JVM, as the command does, and returns the executable, which must run. Every build has a temporary directory, a cache and a working directory of
     * its own, as on another machine: what one build compiled of the C runtime would otherwise hide what a path does to the next.
     */
    private byte[] build(final Path classes, final Path output, final String... options) throws IOException, InterruptedException {
        final List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED",
                "-Djava.io.tmpdir=" + Files.createDirectories(dir.resolve(output.getFileName() + ".tmp")),
                // a macOS executable with -g names its object files, those of the cache too: there the builds of one machine share the cache, as they do in use
                "-Dnabu.cache.dir=" + dir.resolve(System.getProperty("os.name").startsWith("Mac") ? "cache" : output.getFileName() + ".cache"),
                "-cp", System.getProperty("java.class.path"), NativeImage.class.getName(), "--class-path", classes.toString(), "-o", "program", "-d", output.toString()));
        command.addAll(List.of(options));
        command.add("Main");
        final Path log = dir.resolve(output.getFileName() + ".log");
        run(command, log);
        final Path windows = output.resolve("program.exe");
        final Path executable = Files.isRegularFile(windows) ? windows : output.resolve("program");
        final Path run = dir.resolve(output.getFileName() + ".out");
        // where a program built with counters writes them; any other program does not look at it
        run(List.of(executable.toString()), run, Map.of("LLVM_PROFILE_FILE", dir.resolve(output.getFileName() + ".profraw").toString()));
        assertEquals("[20]\n4950\n3.14", Files.readString(run, StandardCharsets.UTF_8).replace("\r\n", "\n").strip());
        // the record of what it was built with, which the provenance takes over: on every system the tools say their version
        final String record = Files.readString(output.resolve("program.build.json"), StandardCharsets.UTF_8);
        System.out.println(record.strip());
        for (final String tool : List.of("jdk", "llvm", "compiler", "libgc")) {
            assertTrue(record.contains("\"" + tool + "\": \"") && !record.contains("\"" + tool + "\": \"unknown\""), record);
        }
        return Files.readAllBytes(executable);
    }

    private static void run(final List<String> command, final Path log) throws IOException, InterruptedException {
        run(command, log, Map.of());
    }

    private static void run(final List<String> command, final Path log, final Map<String, String> environment) throws IOException, InterruptedException {
        final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().putAll(environment);
        final Process process = builder.start();
        if (!process.waitFor(10, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("did not finish: " + command.get(0));
        }
        assertEquals(0, process.exitValue(), () -> {
            try {
                return Files.readString(log);
            } catch (final IOException e) {
                return e.toString();
            }
        });
    }
}
