package io.github.potjerodekool.nabu.nativeimage;

import io.github.potjerodekool.nabu.compiler.backend.native_llvm.Linker;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Random programs ({@link RandomPrograms}) on the JVM and as a native executable must say the same. {@code -Dprograms=<count>} and
 * {@code -Dseed=<seed>} try others, {@code -Dnabu.random.opt=<level>} another optimization level.
 */
class RandomProgramsIT {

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

        // say the first statement of the first program that differs: the smallest thing to start from
        final int program = different.getFirst();
        final List<String> expected = run(built.jvm(Integer.toString(program)));
        final List<String> actual = run(built.natively(Integer.toString(program)));
        int at = 0;
        while (at < expected.size() && at < actual.size() && expected.get(at).equals(actual.get(at))) {
            at++;
        }
        fail("seed " + seed + ": " + different.size() + " of " + count + " programs differ: " + different + "\nprogram " + program
                + ", step " + at + " (statement value): the JVM " + (at < expected.size() ? expected.get(at) : "ends")
                + ", the executable " + (at < actual.size() ? actual.get(at) : "ends") + "\n" + sources.get("app/P" + program + ".java"));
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
        final var javac = ToolProvider.getSystemJavaCompiler();
        Assumptions.assumeTrue(javac != null, "needs a JDK");
        final Path classes = Files.createDirectories(temp.resolve("classes"));
        final var javacArgs = new ArrayList<>(List.of("-d", classes.toString()));
        for (final var source : sources.entrySet()) {
            final Path file = temp.resolve("src").resolve(source.getKey());
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            javacArgs.add(file.toString());
        }
        assertEquals(0, javac.run(null, null, null, javacArgs.toArray(String[]::new)), what);

        final var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "app.Main");
        final Path jar = temp.resolve("random.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest); var walk = Files.walk(classes)) {
            for (final Path file : walk.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }

        final var log = new ByteArrayOutputStream();
        final var print = new PrintStream(log, true, StandardCharsets.UTF_8);
        final Path bin = temp.resolve("bin");
        final int result = NativeImage.run(List.of("--opt", System.getProperty("nabu.random.opt", "DEFAULT"), "-o", "random",
                "-d", bin.toString(), "-jar", jar.toString()), print, print);
        assertEquals(0, result, what + "\n" + log.toString(StandardCharsets.UTF_8));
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
