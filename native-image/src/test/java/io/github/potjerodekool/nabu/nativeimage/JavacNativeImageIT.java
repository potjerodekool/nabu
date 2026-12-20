package io.github.potjerodekool.nabu.nativeimage;

import io.github.potjerodekool.nabu.compiler.backend.native_llvm.Linker;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** javac itself as a native executable: it writes the class files that the javac of the JDK writes. */
class JavacNativeImageIT {

    private static final String SHAPES = """
            package demo;

            import java.util.*;
            import java.util.function.*;
            import java.util.stream.*;

            public class Shapes {
                interface Shape extends Comparable<Shape> {
                    double area();
                    @Override default int compareTo(Shape o) { return Double.compare(area(), o.area()); }
                }
                static final class Square implements Shape {
                    final double s;
                    Square(double s) { this.s = s; }
                    @Override public double area() { return s * s; }
                }
                enum Color { RED, GREEN, BLUE }

                public static void main(String[] args) {
                    List<Shape> shapes = new ArrayList<>(Arrays.asList(new Square(3), new Square(1)));
                    Collections.sort(shapes);
                    Map<Color, Integer> m = new EnumMap<>(Color.class);
                    for (Color c : Color.values()) m.merge(c, c.ordinal() + 1, Integer::sum);
                    for (Color c : m.keySet()) {
                        switch (c) {
                            case RED: System.out.print("r" + m.get(c)); break;
                            default: System.out.print(c);
                        }
                    }
                    Supplier<Integer> size = shapes::size;
                    Runnable anonymous = new Runnable() {
                        @Override public void run() { System.out.println(" " + size.get()); }
                    };
                    anonymous.run();
                    System.out.println(IntStream.range(0, 10).mapToObj(Integer::toString).collect(Collectors.joining()));
                    System.out.println(lib.Greeting.hello("javac"));
                }
            }
            """;

    private static final String GREETING = """
            package lib;

            public class Greeting {
                public static String hello(String name) { return "hello " + name; }
            }
            """;

    @TempDir
    Path temp;

    @Test
    void javacWritesTheSameClassFilesAsTheJdk() throws Exception {
        final String gcc = Linker.resolveCompiler("gcc");
        Assumptions.assumeTrue(!gcc.equals("gcc") && Files.isExecutable(Path.of(gcc)),
                "no gcc: set -Dnabu.gcc=<path> or -Dnabu.toolchain.bin=<dir>");
        final var javac = ToolProvider.getSystemJavaCompiler();
        Assumptions.assumeTrue(javac != null, "needs a JDK");

        final Path launcher = write("launcher/Javac.java", """
                public class Javac {
                    public static void main(String[] args) {
                        System.exit(com.sun.tools.javac.Main.compile(args));
                    }
                }
                """);
        final Path launcherClasses = temp.resolve("launcher-classes");
        assertEquals(0, javac.run(null, null, null, "-d", launcherClasses.toString(), launcher.toString()));
        final var buildOut = new ByteArrayOutputStream();
        final int built = NativeImage.run(
                List.of("-O0", "-cp", launcherClasses.toString(), "-o", "javac", "-d", temp.resolve("bin").toString(), "Javac"),
                new PrintStream(buildOut, true, StandardCharsets.UTF_8), new PrintStream(buildOut, true, StandardCharsets.UTF_8));
        assertEquals(0, built, buildOut.toString(StandardCharsets.UTF_8));
        final Path exe = temp.resolve("bin").resolve("javac" + NativeImage.executableSuffix());

        // the library, in a jar on the class path
        final Path library = write("library/lib/Greeting.java", GREETING);
        final Path libraryClasses = temp.resolve("library-classes");
        assertEquals(0, javac.run(null, null, null, "--release", "8", "-d", libraryClasses.toString(), library.toString()));
        final Path jar = temp.resolve("library.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("lib/Greeting.class"));
            out.write(Files.readAllBytes(libraryClasses.resolve("lib/Greeting.class")));
            out.closeEntry();
        }

        // The executable does not find the classes of the JDK by itself yet: they are given as class files.
        final Path platform = extractJavaBase();
        final Path shapes = write("source/demo/Shapes.java", SHAPES);
        final Map<String, Path> outputs = Map.of("native", temp.resolve("out-native"), "jdk", temp.resolve("out-jdk"));
        for (final var output : outputs.values()) {
            Files.createDirectories(output);
        }
        assertEquals(0, javac.run(null, null, null, arguments(platform, jar, outputs.get("jdk"), shapes).toArray(String[]::new)));
        final var command = new ArrayList<>(List.of(exe.toString()));
        command.addAll(arguments(platform, jar, outputs.get("native"), shapes));
        assertEquals("0\n", run(command), "the native javac");

        final List<Path> expected = classFiles(outputs.get("jdk"));
        assertEquals(expected, classFiles(outputs.get("native")));
        assertTrue(expected.size() > 3, expected.toString());
        for (final Path file : expected) {
            assertArrayEquals(Files.readAllBytes(outputs.get("jdk").resolve(file)),
                    Files.readAllBytes(outputs.get("native").resolve(file)), file.toString());
        }

        // and the same diagnostics for a program with errors
        final Path bad = write("bad/Bad.java", "class Bad {\n  int f() { return \"x\"; }\n}\n");
        final var jdkDiagnostics = new ByteArrayOutputStream();
        final var badArguments = arguments(platform, jar, temp.resolve("out-bad"), bad);
        final int jdkExit = javac.run(null, null, jdkDiagnostics, badArguments.toArray(String[]::new));
        final var badCommand = new ArrayList<>(List.of(exe.toString()));
        badCommand.addAll(badArguments);
        assertEquals(jdkExit + "\n" + jdkDiagnostics.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"),
                exitFirst(run(badCommand)));

        final String version = run(new ArrayList<>(List.of(exe.toString(), "-version")));
        assertTrue(version.startsWith("javac " + Runtime.version().feature()), version);
    }

    /** {@code run} puts the exit code on the last line; the expected text has it first. */
    private static String exitFirst(final String output) {
        final int last = output.lastIndexOf('\n', output.length() - 2) + 1;
        return output.substring(last) + output.substring(0, last);
    }

    private static List<String> arguments(final Path platform, final Path jar, final Path output, final Path source) {
        return List.of("-source", "8", "-target", "8", "-Xlint:-options", "-encoding", "utf8",
                "-bootclasspath", platform.toString(), "-classpath", jar.toString(),
                "-d", output.toString(), source.toString());
    }

    private Path write(final String name, final String content) throws IOException {
        final Path file = temp.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private Path extractJavaBase() throws IOException {
        final Path base = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("modules", "java.base");
        final Path target = temp.resolve("java.base");
        try (Stream<Path> walk = Files.walk(base.resolve("java"))) {
            for (final Path file : walk.filter(Files::isRegularFile).toList()) {
                final Path copy = target.resolve(base.relativize(file).toString());
                Files.createDirectories(copy.getParent());
                Files.copy(file, copy);
            }
        }
        return target;
    }

    private static List<Path> classFiles(final Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).map(root::relativize).sorted().toList();
        }
    }

    /** The output of the command (stdout and stderr) followed by a line with its exit code. */
    private String run(final List<String> command) throws Exception {
        final var builder = new ProcessBuilder(command).redirectErrorStream(true);
        final Path bin = Path.of(Linker.resolveCompiler("gcc")).toAbsolutePath().getParent();
        builder.environment().keySet().stream().filter(k -> k.equalsIgnoreCase("PATH")).findFirst()
                .ifPresent(k -> builder.environment().compute(k, (key, v) -> bin + File.pathSeparator + v));
        final Path log = temp.resolve("run.log");
        final Process process = builder.redirectOutput(log.toFile()).start();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("javac hangs:\n" + Files.readString(log));
        }
        return Files.readString(log).replace("\r\n", "\n") + process.exitValue() + "\n";
    }
}
