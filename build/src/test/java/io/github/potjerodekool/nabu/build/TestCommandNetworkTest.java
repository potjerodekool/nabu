package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code nabu test} with the real JUnit from Maven Central: the tests are compiled, the console launcher is resolved (and locked) and run in
 * another JVM. Needs the network: {@code -Dnabu.network.tests=true}; {@code -Dnabu.test.cache=<dir>} keeps the downloads between runs.
 */
@EnabledIfSystemProperty(named = "nabu.network.tests", matches = "true")
class TestCommandNetworkTest {

    @TempDir
    Path dir;

    private Path ws;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() throws Exception {
        ws = Files.createDirectories(dir.resolve("ws"));
        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"calc\"]\n\n[java]\nmin = 21\n\n[repositories]\ncentral = \"https://repo1.maven.org/maven2\"\n");
        Files.createDirectories(ws.resolve("calc/src/main/java/calc"));
        Files.writeString(ws.resolve("calc/module.toml"), "[module]\nname = \"calc\"\nversion = \"1.0\"\n\n[dependencies]\n"
                + "\"org.junit.jupiter:junit-jupiter\" = { version = \"5.11.4\", scope = \"test\" }\n");
        Files.writeString(ws.resolve("calc/src/main/java/calc/Calc.java"), "package calc;\npublic class Calc { public static int add(int a, int b) { return a + b; } }\n");
        test("CalcTest", "assertEquals(5, Calc.add(2, 3));");
    }

    private void test(final String name, final String body) throws Exception {
        final Path file = ws.resolve("calc/src/test/java/calc/" + name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package calc;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.*;\n"
                + "class " + name + " { @Test void t() { " + body + " } }\n");
    }

    private int run(final String... args) {
        outBytes.reset();
        errBytes.reset();
        final String cache = System.getProperty("nabu.test.cache");
        return new BuildCommand(ws, cache != null ? Path.of(cache) : dir.resolve("cache"), new Transport.Default(),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8))
                .execute(List.of(args));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    @Test
    void passingTestsPassAndTheLauncherIsLocked() throws Exception {
        assertEquals(0, run("test"), out() + err());
        assertTrue(out().contains("tests successful"), out());
        assertTrue(out().contains("tests calc  passed"), out());
        final String lock = Files.readString(ws.resolve("nabu.lock"));
        assertTrue(lock.contains("module calc:junit-console"), lock);
        assertTrue(lock.contains("org.junit.platform:junit-platform-console:1.11.4"), lock);

        // a second run takes the launcher from the lock, and --locked is happy with it
        assertEquals(0, run("test", "--locked", "--offline"), out() + err());
        assertTrue(out().contains("tests calc  passed"), out());
    }

    @Test
    void aFailingTestFailsTheCommand() throws Exception {
        test("BadTest", "assertEquals(6, Calc.add(2, 3));");
        assertEquals(1, run("test"), out() + err());
        assertTrue(out().contains("tests failed"), out());
        assertTrue(out().contains("tests calc  failed"), out());
        assertTrue(err().contains("nabu test: tests failed"), err());
    }

    @Test
    void tagsSelectTheTestsThatRun() throws Exception {
        taggedTest("FastTest", "fast", "assertEquals(5, Calc.add(2, 3));");
        taggedTest("SlowTest", "slow", "fail();");
        assertEquals(1, run("test"), out() + err());
        assertEquals(0, run("test", "--tag", "fast"), out() + err());
        assertEquals(0, run("test", "--exclude-tag", "slow"), out() + err());
        assertEquals(1, run("test", "--tag", "slow"), out() + err());
    }

    private void taggedTest(final String name, final String tag, final String body) throws Exception {
        final Path file = ws.resolve("calc/src/test/java/calc/" + name + ".java");
        Files.writeString(file, String.join(System.lineSeparator(), "package calc;", "import org.junit.jupiter.api.Tag;",
                "import org.junit.jupiter.api.Test;", "import static org.junit.jupiter.api.Assertions.*;",
                "@Tag(\"" + tag + "\") class " + name + " { @Test void t() { " + body + " } }"));
    }

    @Test
    void buildDoesNotRunTheTests() throws Exception {
        test("BadTest", "fail();");
        assertEquals(0, run("build"), out() + err());
        assertFalse(Files.exists(ws.resolve("calc/target/nabu/test-classes")));
    }
}
