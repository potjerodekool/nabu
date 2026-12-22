package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BuildCommandTest {

    @TempDir
    Path dir;

    Path ws;
    Path repo;
    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    @BeforeEach
    void setUp() throws Exception {
        ws = Files.createDirectories(dir.resolve("ws"));
        repo = Files.createDirectories(dir.resolve("repo"));
        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"core\", \"app\"]\n\n[java]\nmin = 21\n\n[repositories]\ncentral = \""
                + repo.toUri() + "\"\n");
        module("core", "", "package ws.core; public class Core { public static String text() { return \"core\"; } }\n", "ws/core/Core.java");
        module("app", "[dependencies]\n\"module:ws.core\" = {}\n", "package ws.app; public class App { public static String text() { return ws.core.Core.text(); } }\n",
                "ws/app/App.java");
    }

    private void module(final String directory, final String toml, final String code, final String source) throws IOException {
        Files.createDirectories(ws.resolve(directory));
        Files.writeString(ws.resolve(directory).resolve("module.toml"), "[module]\nname = \"ws." + directory + "\"\nversion = \"1.0\"\n\n" + toml);
        final Path file = ws.resolve(directory).resolve("src/main/java").resolve(source);
        Files.createDirectories(file.getParent());
        Files.writeString(file, code);
    }

    private int run(final String... args) {
        outBytes.reset();
        errBytes.reset();
        return new BuildCommand(ws, dir.resolve("cache"), new Transport.Default(), new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8)).withSecurity(dir.resolve("home"), java.util.Map.of(), dir.resolve("secdata"))
                .execute(List.of(args));
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private void publish(final String artifact, final String dependencies) throws Exception {
        final String base = artifact + "/" + artifact + "/1/" + artifact + "-1";
        final byte[] pom = ("<project><groupId>" + artifact + "</groupId><artifactId>" + artifact + "</artifactId><version>1</version>"
                + dependencies + "</project>").getBytes(StandardCharsets.UTF_8);
        for (final var entry : List.of(Map(base + ".pom", pom), Map(base + ".jar", "jar".getBytes(StandardCharsets.UTF_8)))) {
            final Path file = repo.resolve(entry.path());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.bytes());
            Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(entry.bytes())));
        }
    }

    private record Entry(String path, byte[] bytes) {
    }

    private static Entry Map(final String path, final byte[] bytes) {
        return new Entry(path, bytes);
    }

    // build and clean

    @Test
    void buildSaysWhatItDidPerModule() {
        assertEquals(0, run("build"));
        assertTrue(out().contains("ws.core  built       core/target/nabu/ws.core-1.0.jar"), out());
        assertTrue(out().contains("ws.app   built       app/target/nabu/ws.app-1.0.jar"), out());
        assertTrue(out().contains("wrote nabu.lock"), out());
        assertTrue(out().contains("2 modules: 2 built, 0 up to date ("), out());
        assertEquals("", err());

        assertEquals(0, run("build"));
        assertTrue(out().contains("ws.core  up to date  core/target/nabu/ws.core-1.0.jar"), out());
        assertTrue(out().contains("2 modules: 0 built, 2 up to date ("), out());
        assertFalse(out().contains("wrote nabu.lock"), out());
    }

    @Test
    void buildWithNamesBuildsThoseAndWhatTheyNeed() {
        assertEquals(0, run("build", "ws.core"));
        assertTrue(out().contains("1 module: 1 built, 0 up to date"), out());
        assertFalse(Files.exists(ws.resolve("app/target/nabu")));
        assertEquals(1, run("build", "nope"));
        assertTrue(err().startsWith("nabu build: there is no module nope"), err());
    }

    @Test
    void buildReportsAFailureOnStderrWithExitCode1() throws Exception {
        Files.writeString(ws.resolve("core/src/main/java/ws/core/Core.java"), "package ws.core;\npublic class Core { int x = \"no\"; }\n");
        assertEquals(1, run("build"));
        assertTrue(err().startsWith("nabu build: ws.core: 1 error in the Java sources:"), err());
        assertTrue(err().contains("src/main/java/ws/core/Core.java:2: error:"), err());
    }

    @Test
    void cleanRemovesTheBuildAndKeepsTheLock() {
        run("build");
        assertTrue(Files.exists(ws.resolve("core/target/nabu")));
        assertEquals(0, run("clean"));
        assertEquals("removed target/nabu of 2 modules\n", out());
        assertFalse(Files.exists(ws.resolve("core/target/nabu")));
        assertFalse(Files.exists(ws.resolve("app/target/nabu")));
        assertTrue(Files.exists(ws.resolve("nabu.lock")));
        assertEquals(0, run("clean"));
        assertEquals("removed target/nabu of 0 modules\n", out());

        run("build");
        assertTrue(out().contains("2 built"), out());
    }

    @Test
    void lockedUsesTheLockAsItIsAndNeverWritesIt() {
        assertEquals(1, run("build", "--locked"));
        assertTrue(err().contains("nabu.lock has no entry for this module"), err());
        assertTrue(err().contains("--locked does not allow"), err());
        assertFalse(Files.exists(ws.resolve("nabu.lock")));

        assertEquals(0, run("build"));
        assertEquals(0, run("build", "--locked"));
        assertFalse(out().contains("wrote nabu.lock"), out());
    }

    @Test
    void aProjectFileOtherThanTheDefault() throws Exception {
        final Path other = dir.resolve("other.toml");
        Files.writeString(other, Files.readString(ws.resolve("project.toml")).replace("members = [\"core\", \"app\"]", "members = [\"core\"]"));
        // members are looked up next to the project file
        Files.createDirectories(dir.resolve("core"));
        Files.copy(ws.resolve("core/module.toml"), dir.resolve("core/module.toml"));
        Files.createDirectories(dir.resolve("core/src"));
        Files.walkFileTree(ws.resolve("core/src"), new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(final Path file, final java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                final Path target = dir.resolve("core/src").resolve(ws.resolve("core/src").relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.copy(file, target);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
        assertEquals(0, run("build", "--project", other.toString()));
        assertTrue(out().contains("1 module: 1 built"), out());
        assertTrue(Files.exists(dir.resolve("nabu.lock")), "the lock is next to the project file");
    }

    // check and deps

    @Test
    void checkReportsTheOrderAndTheProblems() throws Exception {
        assertEquals(0, run("check"));
        assertTrue(out().contains("project.toml: 2 modules, build order [ws.core, ws.app]"), out());

        Files.writeString(ws.resolve("core/module.toml"), Files.readString(ws.resolve("core/module.toml")) + "[dependencies]\n\"module:ws.app\" = {}\n");
        assertEquals(1, run("check"));
        assertTrue(err().contains("cycle"), err());
    }

    @Test
    void depsShowsTheTreeWithScopes() throws Exception {
        publish("liba", "<dependencies><dependency><groupId>libb</groupId><artifactId>libb</artifactId><version>1</version></dependency>"
                + "<dependency><groupId>libc</groupId><artifactId>libc</artifactId><version>1</version><scope>runtime</scope></dependency></dependencies>");
        publish("libb", "");
        publish("libc", "");
        Files.writeString(ws.resolve("core/module.toml"), Files.readString(ws.resolve("core/module.toml"))
                + "[dependencies]\n\"liba:liba\" = { version = \"1\" }\n");

        assertEquals(0, run("deps"));
        assertEquals("ws.core\n  liba:liba:1\n    libb:libb:1\n    libc:libc:1 (runtime)\nws.app\n  module ws.core\n", out());

        assertEquals(0, run("deps", "ws.app"));
        assertEquals("ws.app\n  module ws.core\n", out());
        assertEquals(1, run("deps", "nope"));
    }

    @Test
    void depsOfADependencyThatCannotBeFoundIsAnError() throws Exception {
        Files.writeString(ws.resolve("core/module.toml"), Files.readString(ws.resolve("core/module.toml"))
                + "[dependencies]\n\"missing:missing\" = { version = \"1\" }\n");
        assertEquals(1, run("deps"));
        assertTrue(err().startsWith("nabu deps: ws.core: cannot get missing:missing:1@pom"), err());
    }

    // The command line

    @Test
    void helpAndMistakesOnTheCommandLine() {
        assertEquals(0, run("build", "--help"));
        assertTrue(out().contains("nabu build [module...]"), out());
        assertEquals(2, run("build", "--bogus"));
        assertTrue(err().startsWith("nabu: unknown option: --bogus"), err());
        assertEquals(2, run("build", "--release", "x"));
        assertEquals(2, run("build", "--release"));
        assertEquals(2, run("build", "--jobs", "x"));
        assertEquals(2, run("build", "-j", "0"));
        assertEquals(2, run("build", "-j"));
        assertEquals(2, run("build", "--tests", "X"), "--tests is for nabu test");
        assertEquals(2, run("test", "--tests"));
        assertEquals(2, run("test", "--tag"));
        assertEquals(2, run("build", "--locked", "--update"));
        assertEquals(2, run("clean", "ws.core"));
        assertEquals(2, run("deps", "a", "b"));
        assertEquals(2, run("whatever"));
        assertEquals(2, run("build", "--project"));
    }

    @Test
    void noProjectFileSaysWhereItLooked() throws Exception {
        Files.delete(ws.resolve("project.toml"));
        assertEquals(1, run("build"));
        assertTrue(err().contains("project.toml does not exist"), err());
        assertTrue(err().contains("--project"), err());
    }

    @Test
    void releaseIsPassedOn() throws Exception {
        assertEquals(0, run("build", "--release", "17"));
        final byte[] bytes = Files.readAllBytes(ws.resolve("core/target/nabu/classes/ws/core/Core.class"));
        assertEquals(61, ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff));
    }

    // test

    @Test
    void testWithoutTestSourcesSaysSo() {
        assertEquals(0, run("test"));
        assertTrue(out().contains("tests ws.core  no test sources"), out());
        assertTrue(out().contains("tests ws.app   no test sources"), out());
    }

    @Test
    void testsWithoutJUnitOnTheClassPathAreAnErrorThatSaysWhatToAdd() throws Exception {
        final Path file = ws.resolve("core/src/test/java/ws/core/CoreTest.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package ws.core; class CoreTest { }\n");
        assertEquals(1, run("test", "ws.core"));
        assertTrue(err().startsWith("nabu test: ws.core has tests, but no JUnit on its class path"), err());
        assertTrue(err().contains("org.junit.jupiter:junit-jupiter"), err());
    }

    @Test
    void aCompileErrorInTheTestsIsReported() throws Exception {
        final Path file = ws.resolve("core/src/test/java/ws/core/CoreTest.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package ws.core; class CoreTest { int f() { return \"text\"; } }\n");
        assertEquals(1, run("test", "ws.core"));
        assertTrue(err().contains("error"), err());
    }

    @Test
    void testTakesNamesLikeBuildAndTheSameOptions() {
        assertEquals(0, run("test", "ws.core", "--offline"));
        assertTrue(out().contains("tests ws.core  no test sources"), out());
        assertFalse(out().contains("tests ws.app"), out());
    }

    // The security gate: nabu build and nabu test both go through it

    @Test
    void aVulnerableDependencyFailsNabuBuildAndNabuTestWithExitCode1() throws Exception {
        publish("lib", "");
        module("core", "[dependencies]\n\"lib:lib\" = { version = \"1\" }\n",
                "package ws.core; public class Core { public static String text() { return \"core\"; } }\n", "ws/core/Core.java");
        Files.writeString(ws.resolve("project.toml"), Files.readString(ws.resolve("project.toml")) + "\n[security]\nprofile = \"standard\"\n");
        final Path record = dir.resolve("record.json");
        Files.writeString(record, "{\"id\":\"GHSA-cmd-0001\",\"database_specific\":{\"severity\":\"CRITICAL\"},\"affected\":[{\"package\":{\"ecosystem\":\"Maven\","
                + "\"name\":\"lib:lib\"},\"versions\":[\"1\"]}]}");
        new io.github.potjerodekool.nabu.security.osv.OsvStore(dir.resolve("secdata")).importOsv(record, "fixture", "", java.time.Instant.now());

        for (final var command : List.of("build", "test")) {
            assertEquals(1, run(command), command);
            assertTrue(err().contains("the security gate of the build blocks (FAIL)"), err());
            assertTrue(err().contains("GHSA-cmd-0001"), err());
        }
        assertFalse(Files.exists(ws.resolve("core/target/nabu")));
    }

    // nabu reproduce

    @Test
    void reproduceBuildsTwiceFromCleanAndSaysPerModuleThatTheBytesAreTheSame() throws Exception {
        assertEquals(0, run("reproduce"), err() + out());
        assertTrue(out().contains("ws.core: reproducible (two clean builds gave the same bytes)"), out());
        assertTrue(out().contains("ws.app: reproducible (two clean builds gave the same bytes)"), out());
        assertTrue(out().contains("2 modules: 2 reproducible, 0 not"), out());
        assertTrue(out().contains("environment: java "), out());
        assertTrue(Files.exists(ws.resolve("core/target/nabu/ws.core-1.0.jar")), "the second build is left in place");
        // the result is kept for the jar that was built, and the provenance of that jar says so
        final var result = io.github.potjerodekool.nabu.security.supply.Reproducibility.of(ws, "ws.core", ws.resolve("core/target/nabu/ws.core-1.0.jar"));
        assertEquals(io.github.potjerodekool.nabu.security.supply.Reproducibility.Status.REPRODUCIBLE, result.status(), result.message());
        final var provenance = io.github.potjerodekool.nabu.security.supply.Provenance.write(ws, "ws.core", "0.1.0", java.time.Instant.now(), java.util.Map.of());
        assertTrue(Files.readString(provenance).contains("reproducible: two clean builds gave the same bytes"), Files.readString(provenance));
    }

    @Test
    void reproduceTakesModuleNames() {
        assertEquals(0, run("reproduce", "ws.core"), err() + out());
        assertTrue(out().contains("1 module: 1 reproducible, 0 not"), out());
        assertFalse(out().contains("ws.app"), out());
    }
}
