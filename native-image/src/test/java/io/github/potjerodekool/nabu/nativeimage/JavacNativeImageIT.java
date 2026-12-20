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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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

    private static final String INFO = """
            package proc;

            public @interface Info {
                String suffix() default "Info";
            }
            """;

    /** {@code init} is inherited through this class. */
    private static final String BASE = """
            package proc;

            public abstract class Base extends javax.annotation.processing.AbstractProcessor { }
            """;

    private static final String PROCESSOR = """
            package proc;

            import java.io.*;
            import java.text.Collator;
            import java.util.*;
            import javax.annotation.processing.*;
            import javax.lang.model.SourceVersion;
            import javax.lang.model.element.*;
            import javax.tools.Diagnostic;
            import com.sun.source.util.Trees;

            @SupportedAnnotationTypes("proc.Info")
            @SupportedSourceVersion(SourceVersion.RELEASE_25)
            public class InfoProcessor extends Base {
                private Trees trees;

                @Override public synchronized void init(ProcessingEnvironment env) {
                    super.init(env);
                    trees = Trees.instance(env);
                }

                @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                    for (Element type : round.getElementsAnnotatedWith(Info.class)) {
                        String name = type.getSimpleName() + type.getAnnotation(Info.class).suffix();
                        List<String> fields = new ArrayList<>();
                        for (Element member : type.getEnclosedElements()) {
                            if (member.getKind() == ElementKind.FIELD) fields.add(member.getSimpleName().toString());
                        }
                        fields.sort(Collator.getInstance(Locale.ENGLISH));
                        try (InputStream template = InfoProcessor.class.getResourceAsStream("/proc/template.txt");
                             Writer out = processingEnv.getFiler().createSourceFile(name).openWriter()) {
                            out.write(String.format(new String(template.readAllBytes()), name, String.join(",", fields)));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                        processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE,
                                "generated " + name + " at " + trees.getPath(type).getCompilationUnit()
                                        .getLineMap().getLineNumber(trees.getSourcePositions()
                                        .getStartPosition(trees.getPath(type).getCompilationUnit(),
                                                trees.getTree(type))), type);
                    }
                    return true;
                }
            }
            """;

    private static final String PLUGIN = """
            package proc;

            import com.sun.source.tree.MethodTree;
            import com.sun.source.util.*;

            public class Methods implements Plugin {
                @Override public String getName() { return "Methods"; }

                @Override public void init(JavacTask task, String... args) {
                    Trees trees = Trees.instance(task);
                    task.addTaskListener(new TaskListener() {
                        @Override public void finished(TaskEvent event) {
                            if (event.getKind() != TaskEvent.Kind.ANALYZE) return;
                            new TreePathScanner<Void, Void>() {
                                @Override public Void visitMethod(MethodTree method, Void v) {
                                    System.out.println(trees.getElement(getCurrentPath()));
                                    return super.visitMethod(method, v);
                                }
                            }.scan(trees.getPath(event.getTypeElement()), null);
                        }
                    });
                }
            }
            """;

    private static final String PERSON = """
            @proc.Info
            public class Person {
                String name; int age;
                static String describe() { return PersonInfo.FIELDS; }
            }
            """;

    @TempDir
    Path temp;

    @Test
    void javacWritesTheSameClassFilesAsTheJdk() throws Exception {
        final var javac = assumeToolchain();
        final Path exe = buildJavac(javac, "");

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

        // without options for the platform (the classes of JAVA_HOME), and with --release (from its ct.sym)
        final Path shapes = write("source/demo/Shapes.java", SHAPES);
        for (final List<String> platform : List.of(List.<String>of(),
                List.of("--release", "8", "-Xlint:-options"), List.of("--release", "17"))) {
            final String name = platform.isEmpty() ? "default" : "release-" + platform.get(1);
            final Path jdkOutput = Files.createDirectories(temp.resolve(name + "-jdk"));
            final Path nativeOutput = Files.createDirectories(temp.resolve(name + "-native"));
            assertEquals(0, javac.run(null, null, null,
                    arguments(platform, jar, jdkOutput, shapes).toArray(String[]::new)));
            final var command = new ArrayList<>(List.of(exe.toString()));
            command.addAll(arguments(platform, jar, nativeOutput, shapes));
            assertEquals("0\n", run(command), "the native javac, " + name);

            final List<Path> expected = classFiles(jdkOutput);
            assertEquals(expected, classFiles(nativeOutput), name);
            assertTrue(expected.size() > 3, expected.toString());
            for (final Path file : expected) {
                assertArrayEquals(Files.readAllBytes(jdkOutput.resolve(file)),
                        Files.readAllBytes(nativeOutput.resolve(file)), name + " " + file);
            }
        }

        // and the same diagnostics for a program with errors
        final Path bad = write("bad/Bad.java", "class Bad {\n  int f() { return \"x\"; }\n}\n");
        final var jdkDiagnostics = new ByteArrayOutputStream();
        final var badArguments = arguments(List.of(), jar, temp.resolve("out-bad"), bad);
        final int jdkExit = javac.run(null, null, jdkDiagnostics, badArguments.toArray(String[]::new));
        final var badCommand = new ArrayList<>(List.of(exe.toString()));
        badCommand.addAll(badArguments);
        assertEquals(jdkExit + "\n" + jdkDiagnostics.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"),
                exitFirst(run(badCommand)));

        final String version = run(new ArrayList<>(List.of(exe.toString(), "-version")));
        assertTrue(version.startsWith("javac " + Runtime.version().feature()), version);
    }

    /** A processor and a compiler plugin on the build class path are part of the native javac. */
    @Test
    void processorsAndPluginsAreBuiltIn() throws Exception {
        final var javac = assumeToolchain();
        final Path processor = temp.resolve("processor-classes");
        final var sources = new ArrayList<>(List.of("-d", processor.toString()));
        for (final var source : List.of(write("processor/proc/Info.java", INFO),
                write("processor/proc/Base.java", BASE),
                write("processor/proc/InfoProcessor.java", PROCESSOR),
                write("processor/proc/Methods.java", PLUGIN))) {
            sources.add(source.toString());
        }
        assertEquals(0, javac.run(null, null, null, sources.toArray(String[]::new)));
        write("processor-classes/proc/template.txt",
                "public class %s { static final String FIELDS = \"%s\"; }\n");
        write("processor-classes/META-INF/services/javax.annotation.processing.Processor", "proc.InfoProcessor\n");
        write("processor-classes/META-INF/services/com.sun.source.util.Plugin", "proc.Methods\n");
        final Path exe = buildJavac(javac, File.pathSeparator + processor);

        final Path person = write("source/Person.java", PERSON);
        final Path jdkOutput = Files.createDirectories(temp.resolve("jdk"));
        final Path nativeOutput = Files.createDirectories(temp.resolve("native"));
        final var common = List.of("-proc:full", "-Xplugin:Methods", "-classpath", processor.toString());
        // the plugin prints to System.out, which the in-process javac does not redirect: run the JDK's javac too
        final var jdkCommand = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "javac" + NativeImage.executableSuffix()).toString(),
                "-processorpath", processor.toString()));
        jdkCommand.addAll(common);
        jdkCommand.addAll(List.of("-d", jdkOutput.toString(), person.toString()));
        final var nativeCommand = new ArrayList<>(List.of(exe.toString()));
        nativeCommand.addAll(common);
        nativeCommand.addAll(List.of("-d", nativeOutput.toString(), person.toString()));

        final String expectedOutput = run(jdkCommand);
        assertTrue(expectedOutput.contains("generated PersonInfo at 1") && expectedOutput.contains("describe()")
                && expectedOutput.endsWith("\n0\n"), expectedOutput);
        assertEquals(expectedOutput, run(nativeCommand));
        final List<Path> expected = classFiles(jdkOutput);
        assertEquals(expected, classFiles(nativeOutput));
        assertEquals(3, expected.size(), expected.toString()); // two classes and the generated source
        for (final Path file : expected) {
            assertArrayEquals(Files.readAllBytes(jdkOutput.resolve(file)),
                    Files.readAllBytes(nativeOutput.resolve(file)), file.toString());
        }
    }

    private static javax.tools.JavaCompiler assumeToolchain() {
        final String gcc = Linker.resolveCompiler("gcc");
        Assumptions.assumeTrue(!gcc.equals("gcc") && Files.isExecutable(Path.of(gcc)),
                "no gcc: set -Dnabu.gcc=<path> or -Dnabu.toolchain.bin=<dir>");
        final var javac = ToolProvider.getSystemJavaCompiler();
        Assumptions.assumeTrue(javac != null, "needs a JDK");
        return javac;
    }

    /** A native javac, with {@code moreClassPath} on the class path of the build. */
    private Path buildJavac(final javax.tools.JavaCompiler javac, final String moreClassPath) throws Exception {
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
                List.of("-O0", "-cp", launcherClasses + moreClassPath, "-o", "javac", "-d",
                        temp.resolve("bin").toString(), "Javac"),
                new PrintStream(buildOut, true, StandardCharsets.UTF_8),
                new PrintStream(buildOut, true, StandardCharsets.UTF_8));
        assertEquals(0, built, buildOut.toString(StandardCharsets.UTF_8));
        return temp.resolve("bin").resolve("javac" + NativeImage.executableSuffix());
    }

    /** {@code run} puts the exit code on the last line; the expected text has it first. */
    private static String exitFirst(final String output) {
        final int last = output.lastIndexOf('\n', output.length() - 2) + 1;
        return output.substring(last) + output.substring(0, last);
    }

    private static List<String> arguments(final List<String> platform, final Path jar, final Path output,
                                          final Path source) {
        final var arguments = new ArrayList<>(platform);
        arguments.addAll(List.of("-encoding", "utf8", "-classpath", jar.toString(), "-d", output.toString(),
                source.toString()));
        return arguments;
    }

    private Path write(final String name, final String content) throws IOException {
        final Path file = temp.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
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
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        final Path log = temp.resolve("run.log");
        final Process process = builder.redirectOutput(log.toFile()).start();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("javac hangs:\n" + Files.readString(log));
        }
        return Files.readString(log).replace("\r\n", "\n") + process.exitValue() + "\n";
    }
}
