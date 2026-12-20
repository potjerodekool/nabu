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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A JUnit test runner as a native executable: it runs the tests built into it as the JVM does. */
class TestRunnerNativeImageIT {

    private static final String SMOKE = """
            package demo;

            import java.lang.annotation.*;
            import org.junit.jupiter.api.Test;

            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.METHOD)
            @Test
            public @interface Smoke { }
            """;

    private static final String BASE = """
            package demo;

            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            public abstract class BaseTest {
                @Test void inherited() { assertTrue(getClass().getSimpleName().endsWith("Test")); }
            }
            """;

    private static final String EXTENSION = """
            package demo;

            import org.junit.jupiter.api.extension.*;

            public class Announce implements BeforeEachCallback {
                @Override public void beforeEach(ExtensionContext context) {
                    System.out.println("before " + context.getRequiredTestMethod().getName());
                }
            }
            """;

    private static final String CALC = """
            package demo;

            import org.junit.jupiter.api.*;
            import org.junit.jupiter.api.extension.ExtendWith;
            import org.junit.jupiter.params.ParameterizedTest;
            import org.junit.jupiter.params.provider.*;
            import java.util.stream.Stream;
            import static org.junit.jupiter.api.Assertions.*;

            class CalcTest extends BaseTest {
                private int base;
                static int all;

                enum Color { RED, GREEN }

                @BeforeAll static void once() { all = 1; }
                @BeforeEach void setUp() { base = 40; }
                @Test void adds() { assertEquals(42, base + 2); assertEquals(1, all); }
                @Test @DisplayName("fails on purpose") void fails() { assertEquals(1, 2, "one is not two"); }
                @Test void throwing() {
                    var e = assertThrows(IllegalStateException.class, () -> { throw new IllegalStateException("x"); });
                    assertEquals("x", e.getMessage());
                }
                @Test @Disabled("later") void skipped() { }
                @Smoke void composed() { }
                @ParameterizedTest @ValueSource(ints = {1, 2, 3}) void positive(int i) { assertTrue(i > 0); }
                @ParameterizedTest @CsvSource({"a,1", "'b,c',3"}) void lengths(String s, int n) {
                    assertEquals(n, s.length());
                }
                @ParameterizedTest @MethodSource("words") void words(String w) { assertFalse(w.isEmpty()); }
                static Stream<String> words() { return Stream.of("x", "y"); }
                @ParameterizedTest @EnumSource(Color.class) void colors(Color c) { assertNotNull(c); }
                @TestFactory Stream<DynamicTest> dynamic() {
                    return Stream.of(DynamicTest.dynamicTest("d", () -> assertNotNull(this)));
                }
                @Nested class Inner {
                    @Test @ExtendWith(Announce.class) void seesOuter() { assertEquals(40, base); }
                }
            }
            """;

    private static final String RUNNER = """
            import java.io.IOException;
            import java.io.InputStream;
            import java.io.UncheckedIOException;
            import java.nio.charset.StandardCharsets;
            import java.util.*;
            import org.junit.platform.engine.DiscoverySelector;
            import org.junit.platform.launcher.core.*;
            import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
            import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

            public class RunTests {
                public static void main(String[] args) {
                    var request = LauncherDiscoveryRequestBuilder.request().selectors(selectors(args)).build();
                    var listener = new SummaryGeneratingListener();
                    LauncherFactory.create().execute(request, listener);
                    var summary = listener.getSummary();
                    System.out.println("found=" + summary.getTestsFoundCount() + " ok=" + summary.getTestsSucceededCount()
                            + " failed=" + summary.getTestsFailedCount() + " skipped=" + summary.getTestsSkippedCount());
                    for (var failure : summary.getFailures()) {
                        System.out.println(failure.getTestIdentifier().getDisplayName() + ": "
                                + failure.getException().getMessage());
                    }
                }

                /* The native runner has the names of its test classes as a resource, the JVM gets them as arguments. */
                private static List<DiscoverySelector> selectors(String[] args) {
                    List<String> names = List.of(args);
                    try (InputStream in = RunTests.class.getResourceAsStream("/META-INF/nabu/test-classes")) {
                        if (in != null) names = List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\n"));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    List<DiscoverySelector> selectors = new ArrayList<>();
                    for (String name : names) selectors.add(selectClass(name));
                    return selectors;
                }
            }
            """;

    @TempDir
    Path temp;

    @Test
    void testsAreBuiltInAndRunAsOnTheJvm() throws Exception {
        final String gcc = Linker.resolveCompiler("gcc");
        Assumptions.assumeTrue(!gcc.equals("gcc") && Files.isExecutable(Path.of(gcc)),
                "no gcc: set -Dnabu.gcc=<path> or -Dnabu.toolchain.bin=<dir>");
        final var javac = ToolProvider.getSystemJavaCompiler();
        Assumptions.assumeTrue(javac != null, "needs a JDK");

        final String libraries = libraries();
        final Path classes = temp.resolve("classes");
        final var arguments = new ArrayList<>(List.of("-d", classes.toString(), "-classpath", libraries));
        for (final var source : List.of(write("source/demo/Smoke.java", SMOKE),
                write("source/demo/BaseTest.java", BASE),
                write("source/demo/Announce.java", EXTENSION),
                write("source/demo/CalcTest.java", CALC),
                write("source/RunTests.java", RUNNER))) {
            arguments.add(source.toString());
        }
        assertEquals(0, javac.run(null, null, null, arguments.toArray(String[]::new)));

        final var buildOut = new ByteArrayOutputStream();
        final int built = NativeImage.run(
                List.of("-O0", "-cp", classes + File.pathSeparator + libraries, "-o", "runtests", "-d",
                        temp.resolve("bin").toString(), "RunTests"),
                new PrintStream(buildOut, true, StandardCharsets.UTF_8),
                new PrintStream(buildOut, true, StandardCharsets.UTF_8));
        assertEquals(0, built, buildOut.toString(StandardCharsets.UTF_8));

        final String expected = run(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java" + NativeImage.executableSuffix()).toString(),
                "-cp", classes + File.pathSeparator + libraries, "RunTests", "demo.CalcTest"));
        assertTrue(expected.contains("found=17 ok=15 failed=1 skipped=1"), expected);
        assertEquals(expected, run(List.of(
                temp.resolve("bin").resolve("runtests" + NativeImage.executableSuffix()).toString())));
    }

    /** The jars of the JUnit Platform and Jupiter on the class path of this test. */
    private static String libraries() throws Exception {
        final var jars = new ArrayList<String>();
        for (final String type : List.of(
                "org.junit.jupiter.api.Test",
                "org.junit.jupiter.engine.JupiterTestEngine",
                "org.junit.jupiter.params.ParameterizedTest",
                "org.junit.platform.commons.JUnitException",
                "org.junit.platform.engine.TestEngine",
                "org.junit.platform.launcher.Launcher",
                "org.opentest4j.AssertionFailedError",
                "org.apiguardian.api.API",
                "org.jspecify.annotations.Nullable")) {
            try {
                jars.add(Path.of(Class.forName(type).getProtectionDomain().getCodeSource().getLocation().toURI())
                        .toString());
            } catch (final ClassNotFoundException e) {
                // only the annotations of some JUnit versions
            }
        }
        return jars.stream().distinct().collect(Collectors.joining(File.pathSeparator));
    }

    private Path write(final String name, final String content) throws IOException {
        final Path file = temp.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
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
            throw new AssertionError("the tests hang:\n" + Files.readString(log));
        }
        try (Stream<String> lines = Files.lines(log)) {
            return lines.collect(Collectors.joining("\n")) + "\n" + process.exitValue() + "\n";
        }
    }
}
