package io.github.potjerodekool.nabu.nativeimage;

import io.github.potjerodekool.nabu.compiler.backend.native_llvm.Linker;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Random programs ({@link RandomPrograms}) on the JVM and as a native executable must say the same. {@code -Dprograms=<count>} and
 * {@code -Dseed=<seed>} try others, {@code -Dnabu.random.opt=<level>} another optimization level. A program that differs is made
 * smaller ({@link ProgramReducer}) for about {@code -Dnabu.random.reduce=<seconds>}; 0 turns that off.
 */
class RandomProgramsIT {

    /** How many smaller sources of a program that differs share an executable. */
    private static final int CANDIDATES = 40;

    @TempDir
    Path temp;

    @Test
    void theExecutableComputesWhatTheJvmComputes() throws Exception {
        final long seed = Long.getLong("seed", 1);
        final int count = Integer.getInteger("programs", 40);
        final var sources = RandomPrograms.generate(seed, count);
        final var built = build(sources, "seed " + seed);

        final List<String> jvm = run(built.jvm());
        final List<String> natively = run(built.natively());
        assertEquals(count, jvm.size(), String.join("\n", jvm));
        final var different = new ArrayList<Integer>();
        for (int i = 0; i < count; i++) {
            if (i >= natively.size() || !jvm.get(i).equals(natively.get(i))) {
                different.add(i);
            }
        }
        if (different.isEmpty()) {
            return;
        }

        // say the first statement of the first program that differs, in as small a source as we can find
        final int program = different.getFirst();
        final String difference = firstDifference(built, program);
        fail("seed " + seed + ": " + different.size() + " of " + count + " programs differ: " + different + "\nprogram " + program
                + ", " + difference + "\n" + smallest(program, sources.get(RandomPrograms.file(program))));
    }

    /** Where the values that the program assigns first differ, or {@code null} when they do not. */
    private String firstDifference(final Built built, final int program) throws Exception {
        final List<String> expected = run(built.jvm(Integer.toString(program)));
        final List<String> actual = run(built.natively(Integer.toString(program)));
        if (expected.equals(actual)) {
            return null;
        }
        int at = 0;
        while (at < expected.size() && at < actual.size() && expected.get(at).equals(actual.get(at))) {
            at++;
        }
        return "step " + at + " (statement value): the JVM " + (at < expected.size() ? expected.get(at) : "ends")
                + ", the executable " + (at < actual.size() ? actual.get(at) : "ends");
    }

    /** The source of a program that differs, reduced as far as it still differs in an executable of its own kind. */
    private String smallest(final int program, final String source) throws Exception {
        final long seconds = Long.getLong("nabu.random.reduce", 600);
        if (seconds <= 0) {
            return source;
        }
        final var differences = new HashMap<String, String>();
        final var builds = new int[1];
        final Function<List<String>, List<Boolean>> differ = candidates -> differ(program, candidates, differences, builds);
        if (!differ.apply(List.of(source)).getFirst()) {
            return "not reduced: built alone it does not differ\n" + source;
        }
        final String reduced = ProgramReducer.reduce(source, candidate -> compiles(program, candidate), differ, CANDIDATES,
                TimeUnit.SECONDS.toMillis(seconds));
        final String difference = differences.getOrDefault(reduced, differences.get(source));
        return "reduced with " + builds[0] + " builds, " + difference + "\n" + reduced;
    }

    private boolean compiles(final int program, final String source) {
        final Path directory = temp.resolve("compile");
        try {
            compile(Map.of("app/Main.java", RandomPrograms.main(List.of(program)), RandomPrograms.file(program), source), directory);
            return true;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final AssertionError e) {
            return false;
        } finally {
            delete(directory);
        }
    }

    /**
     * Which of these sources of a program say something else natively than on the JVM. They share an executable, each under a
     * number of its own; when it cannot be built, its halves are tried.
     */
    private List<Boolean> differ(final int program, final List<String> candidates, final Map<String, String> differences, final int[] builds) {
        final var sources = new LinkedHashMap<String, String>();
        final var numbers = new ArrayList<Integer>();
        for (int i = 0; i < candidates.size(); i++) {
            sources.put(RandomPrograms.file(i), candidates.get(i).replaceFirst("class P" + program + " ", "class P" + i + " "));
            numbers.add(i);
        }
        sources.put("app/Main.java", RandomPrograms.main(numbers));
        final Path directory = temp.resolve("attempt" + builds[0]++);
        try {
            final Built built = build(sources, directory);
            final var result = new ArrayList<Boolean>();
            for (int i = 0; i < candidates.size(); i++) {
                String difference = null;
                try {
                    difference = firstDifference(built, i);
                } catch (final AssertionError e) {
                    // does not end: not the failure that we look for
                }
                if (difference != null) {
                    differences.put(candidates.get(i), difference);
                }
                result.add(difference != null);
            }
            return result;
        } catch (final Exception | AssertionError e) {
            if (candidates.size() == 1) {
                return List.of(false);
            }
            final int half = candidates.size() / 2;
            final var result = new ArrayList<>(differ(program, candidates.subList(0, half), differences, builds));
            result.addAll(differ(program, candidates.subList(half, candidates.size()), differences, builds));
            return result;
        } finally {
            delete(directory);
        }
    }

    /** As well as it goes: an executable of every attempt would fill the disk, and what stays goes with the test. */
    private static void delete(final Path directory) {
        if (Files.exists(directory)) {
            try (var walk = Files.walk(directory)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (final IOException e) {
                // the temporary directory of the test is deleted at its end
            }
        }
    }

    /** A subclass that names an inherited static member initializes only the class that declares it (JLS 12.4.1). */
    @Test
    void anInheritedStaticMemberInitializesOnlyItsDeclaringClass() throws Exception {
        final var built = build(Map.of("app/Main.java", """
                package app;

                public class Main {
                    static class Parent {
                        static int made = 7;

                        static {
                            System.out.println("Parent");
                        }

                        static int next() {
                            return ++made;
                        }
                    }

                    static class Field extends Parent {
                        static {
                            System.out.println("Field");
                        }
                    }

                    static class Method extends Parent {
                        static {
                            System.out.println("Method");
                        }
                    }

                    public static void main(String[] args) {
                        System.out.println(Field.made);
                        Field.made = 3;
                        System.out.println(Method.next());
                    }
                }
                """), "inherited statics");

        final List<String> expected = List.of("Parent", "7", "4");
        assertEquals(expected, run(built.jvm()));
        assertEquals(expected, run(built.natively()));
    }

    /** A jar and the native executable made from it. */
    private record Built(Path jar, Path exe) {
        List<String> jvm(final String... args) {
            final var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", jar.toString()));
            command.addAll(List.of(args));
            return command;
        }

        List<String> natively(final String... args) {
            final var command = new ArrayList<>(List.of(exe.toString()));
            command.addAll(List.of(args));
            return command;
        }
    }

    private Built build(final Map<String, String> sources, final String what) throws Exception {
        final String gcc = Linker.resolveCompiler("gcc");
        Assumptions.assumeTrue(!gcc.equals("gcc") && Files.isExecutable(Path.of(gcc)), "no gcc: set -Dnabu.gcc=<path> or -Dnabu.toolchain.bin=<dir>");
        Assumptions.assumeTrue(ToolProvider.getSystemJavaCompiler() != null, "needs a JDK");
        try {
            return build(sources, temp.resolve("all"));
        } catch (final AssertionError e) {
            throw new AssertionError(what + ": " + e.getMessage(), e);
        }
    }

    /** The directory with the classes. */
    private static Path compile(final Map<String, String> sources, final Path directory) throws IOException {
        final Path classes = Files.createDirectories(directory.resolve("classes"));
        final var javacArgs = new ArrayList<>(List.of("-d", classes.toString()));
        for (final var source : sources.entrySet()) {
            final Path file = directory.resolve("src").resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            javacArgs.add(file.toString());
        }
        final var errors = new ByteArrayOutputStream();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, errors, javacArgs.toArray(String[]::new)),
                () -> errors.toString(StandardCharsets.UTF_8));
        return classes;
    }

    private Built build(final Map<String, String> sources, final Path directory) throws Exception {
        final Path classes = compile(sources, directory);

        final var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "app.Main");
        final Path jar = directory.resolve("random.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest); var walk = Files.walk(classes)) {
            for (final Path file : walk.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }

        final var log = new ByteArrayOutputStream();
        final var print = new PrintStream(log, true, StandardCharsets.UTF_8);
        final Path bin = directory.resolve("bin");
        final int result = NativeImage.run(List.of("--opt", System.getProperty("nabu.random.opt", "DEFAULT"), "-o", "random",
                "-d", bin.toString(), "-jar", jar.toString()), print, print);
        assertEquals(0, result, () -> log.toString(StandardCharsets.UTF_8));
        return new Built(jar, bin.resolve("random" + NativeImage.executableSuffix()));
    }

    /** The lines that the command prints; a program that stops early gives fewer. */
    private List<String> run(final List<String> command) throws Exception {
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        final Path toolchain = Path.of(Linker.resolveCompiler("gcc")).toAbsolutePath().getParent();
        builder.environment().keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst()
                .ifPresent(k -> builder.environment().compute(k, (key, v) -> toolchain + File.pathSeparator + v));
        final var output = temp.resolve("output.txt");
        builder.redirectOutput(output.toFile());
        final Process process = builder.start();
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "does not end: " + command);
        return new String(Files.readAllBytes(output), StandardCharsets.UTF_8).lines().toList();
    }
}
