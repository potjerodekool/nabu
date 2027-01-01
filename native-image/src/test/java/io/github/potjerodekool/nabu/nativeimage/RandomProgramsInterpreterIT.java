package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The random programs ({@link RandomPrograms}) in the bytecode interpreter of {@code runtime/}, and with its JIT when
 * {@code NABU_JIT_LIB} names the library, must say what they say on the JVM. It is asked for with
 * {@code -Dnabu.random.interpreter=true}. The programs leave out the identity of boxes, which the interpreter does not have.
 * {@code -Dseed}, {@code -Dprograms} and {@code -Dnabu.random.reduce} are those of {@link RandomProgramsIT}. Linux and macOS, with a C compiler as {@code cc}.
 */
@EnabledOnOs({OS.LINUX, OS.MAC})
@EnabledIfSystemProperty(named = "nabu.random.interpreter", matches = "true")
class RandomProgramsInterpreterIT {

    private static final int CANDIDATES = 40;

    @TempDir
    Path temp;

    private Path interpreter;
    private Path jdk;

    @Test
    void theInterpreterComputesWhatTheJvmComputes() throws Exception {
        final long seed = Long.getLong("seed", 1);
        final int count = Integer.getInteger("programs", 40);
        final var sources = RandomPrograms.generate(seed, count, false);
        final Path classes = RandomProgramsIT.compile(sources, temp.resolve("all"));
        buildInterpreter();
        extractJdk();

        final var modes = new ArrayList<>(List.of(Map.of("NABU_JIT", "0")));
        if (System.getenv("NABU_JIT_LIB") != null) {
            modes.add(Map.of("NABU_JIT_THRESHOLD", "2"));
        }
        final var failures = new StringBuilder();
        for (final var mode : modes) {
            final var different = new LinkedHashMap<Integer, String>();
            for (int i = 0; i < count; i++) {
                final String difference = difference(classes, i, mode);
                if (difference != null) {
                    different.put(i, difference);
                }
            }
            if (!different.isEmpty()) {
                failures.append(mode).append(": ").append(different.size()).append(" of ").append(count).append(" programs differ\n");
                different.forEach((program, difference) -> failures.append("  program ").append(program).append(", ").append(difference).append('\n'));
                final int first = different.keySet().iterator().next();
                failures.append("program ").append(first).append(", ").append(smallest(first, sources.get(RandomPrograms.file(first)), mode));
            }
        }
        if (!failures.isEmpty()) {
            fail("seed " + seed + "\n" + failures);
        }
    }

    /** Where what the program says first differs, or {@code null} when it does not. */
    private String difference(final Path classes, final int program, final Map<String, String> mode) throws Exception {
        final String number = Integer.toString(program);
        final Result expected = run(List.of(java("java"), "-cp", classes.toString(), "app.Main", number), classes, Map.of());
        final Result actual = run(List.of(interpreter.toString(), classes.resolve("app/Main.class").toString(), "app/Main", number), classes, mode);
        if (expected.equals(actual)) {
            return null;
        }
        int at = 0;
        while (at < expected.lines().size() && at < actual.lines().size() && expected.lines().get(at).equals(actual.lines().get(at))) {
            at++;
        }
        return "step " + at + " (statement value): the JVM " + (at < expected.lines().size() ? expected.lines().get(at) : "ends")
                + ", the interpreter " + (at < actual.lines().size() ? actual.lines().get(at) : "ends, exit code " + actual.exit());
    }

    /** The source of a program that differs, reduced as far as it still differs. */
    private String smallest(final int program, final String source, final Map<String, String> mode) {
        final long seconds = Long.getLong("nabu.random.reduce", 600);
        if (seconds <= 0) {
            return source;
        }
        final var differences = new LinkedHashMap<String, String>();
        final String reduced = ProgramReducer.reduce(source, candidate -> differs(program, candidate, null, differences),
                candidates -> candidates.stream().map(candidate -> differs(program, candidate, mode, differences)).toList(), CANDIDATES,
                TimeUnit.SECONDS.toMillis(seconds));
        return "reduced: " + differences.getOrDefault(reduced, "no smaller source found") + "\n" + reduced;
    }

    /** Without a mode: whether the source compiles. */
    private boolean differs(final int program, final String source, final Map<String, String> mode, final Map<String, String> differences) {
        final Path directory = temp.resolve("attempt");
        try {
            final Path classes = RandomProgramsIT.compile(
                    Map.of("app/Main.java", RandomPrograms.main(List.of(program)), RandomPrograms.file(program), source), directory);
            if (mode == null) {
                return true;
            }
            final String difference = difference(classes, program, mode);
            if (difference != null) {
                differences.put(source, difference);
            }
            return difference != null;
        } catch (final Exception | AssertionError e) {
            return false;
        } finally {
            RandomProgramsIT.delete(directory);
        }
    }

    private void buildInterpreter() throws Exception {
        final Path runtime = Path.of(System.getProperty("nabu.runtime.dir", "../runtime")).toAbsolutePath();
        interpreter = temp.resolve("interpreter");
        final var command = new ArrayList<>(List.of("cc", "-w", "-O2", "-fno-strict-aliasing", "-DNABU_GC_NONE", "-I" + runtime, "-o",
                interpreter.toString()));
        for (final String source : List.of("test_run.c", "nabu_runtime.c", "gc_none.c", "nabu_interpreter.c", "nabu_classfile.c", "test_stubs.c")) {
            command.add(runtime.resolve(source).toString());
        }
        command.addAll(List.of("-lpthread", "-ldl", "-lm"));
        final Result result = run(command, temp, Map.of());
        assertEquals(0, result.exit(), String.join("\n", result.lines()));
    }

    /** The classes of java.base, where the interpreter reads them. */
    private void extractJdk() throws Exception {
        jdk = temp.resolve("dev");
        final Path extracted = temp.resolve("extracted");
        final Result result = run(List.of(java("jimage"), "extract", "--dir", extracted.toString(), "--include", "regex:/java.base/.*",
                Path.of(System.getProperty("java.home"), "lib", "modules").toString()), temp, Map.of());
        assertEquals(0, result.exit(), String.join("\n", result.lines()));
        Files.createDirectories(jdk.resolve("jdkclasses"));
        Files.move(extracted.resolve("java.base"), jdk.resolve("jdkclasses/classes"));
    }

    private static String java(final String tool) {
        return Path.of(System.getProperty("java.home"), "bin", tool).toString();
    }

    /** What a command printed and how it ended; one that does not end within a minute is stopped. */
    private record Result(List<String> lines, int exit) {
    }

    private Result run(final List<String> command, final Path classes, final Map<String, String> environment) throws IOException, InterruptedException {
        final var builder = new ProcessBuilder(command);
        builder.environment().put("NABU_CLASSPATH", classes.toString());
        builder.environment().put("NABU_SYSPROPS", "user.language=en|user.country=US");
        if (jdk != null) {
            builder.environment().put("NABU_DEV_DIR", jdk.toString());
        }
        builder.environment().putAll(environment);
        final var output = temp.resolve("interpreter-output.txt");
        builder.redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        final Process process = builder.start();
        final boolean ended = process.waitFor(60, TimeUnit.SECONDS);
        if (!ended) {
            process.destroyForcibly().waitFor();
        }
        return new Result(new String(Files.readAllBytes(output), StandardCharsets.UTF_8).lines().toList(), ended ? process.exitValue() : -1);
    }
}
