package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.WorkspaceBuilder.Status;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Parser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceBuilderTest {

    @TempDir
    Path dir;

    Path repo;
    Path workspace;
    Path projectFile;
    byte[] libJar;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(dir.resolve("repo"));
        workspace = Files.createDirectories(dir.resolve("ws"));
        projectFile = workspace.resolve("project.toml");

        // lib:lib:1 is a real jar: built here, and put in the repository with its pom and checksums
        final Path libModule = Files.createDirectories(dir.resolve("libsrc"));
        Files.writeString(libModule.resolve("module.toml"), "[module]\nname = \"lib\"\nversion = \"1\"\n");
        write(libModule.resolve("src/main/java/lib/Util.java"), "package lib; public class Util { public static String text() { return \"lib\"; } }\n");
        libJar = Files.readAllBytes(new ModuleBuilder().build(Parser.parseModule(libModule.resolve("module.toml")), List.of(),
                ModuleBuilder.Options.defaults()).jar());
        publish("lib", "lib", "1", libJar, "");

        Files.writeString(projectFile, "[workspace]\nmembers = [\"core\", \"api\", \"app\"]\n\n[java]\nmin = 21\n\n[repositories]\ncentral = \""
                + repo.toUri() + "\"\n");
        module("core", "[dependencies]\n\"lib:lib\" = { version = \"1\" }\n", "ws/core/Core.java",
                "package ws.core; public class Core { public static String text() { return \"core+\" + lib.Util.text(); } }\n");
        module("api", "[dependencies]\n\"module:ws.api.core\" = {}\n".replace("ws.api.core", "ws.core"), "ws/api/Api.java",
                "package ws.api; public class Api { public static String text() { return \"api>\" + ws.core.Core.text(); } }\n");
        // app uses lib directly: it comes through core, which has it in compile scope
        module("app", "[dependencies]\n\"module:ws.api\" = {}\n", "ws/app/App.java",
                "package ws.app; public class App { public static String text() { return \"app>\" + ws.api.Api.text() + \"|\" + lib.Util.text(); } }\n");
    }

    private void module(final String directory, final String toml, final String source, final String code) throws IOException {
        final String name = "ws." + directory;
        Files.createDirectories(workspace.resolve(directory));
        Files.writeString(workspace.resolve(directory).resolve("module.toml"), "[module]\nname = \"" + name + "\"\nversion = \"1.0\"\n\n" + toml);
        write(workspace.resolve(directory).resolve("src/main/java").resolve(source), code);
    }

    private static void write(final Path file, final String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void publish(final String group, final String artifact, final String version, final byte[] jar, final String dependencies) throws Exception {
        final String base = group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version;
        final byte[] pom = ("<project><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId><version>" + version
                + "</version>" + dependencies + "</project>").getBytes(StandardCharsets.UTF_8);
        for (final var f : Map.of(base + ".pom", pom, base + ".jar", jar).entrySet()) {
            final Path file = repo.resolve(f.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, f.getValue());
            Files.writeString(file.resolveSibling(file.getFileName() + ".sha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(f.getValue())));
        }
    }

    private WorkspaceBuilder builder() {
        return new WorkspaceBuilder(dir.resolve("cache"), new Transport.Default());
    }

    private WorkspaceBuilder.Outcome build(final WorkspaceBuilder.Options options, final String... only) {
        return builder().build(projectFile, List.of(only), options);
    }

    private WorkspaceBuilder.Outcome build() {
        return build(WorkspaceBuilder.Options.defaults());
    }

    private static Map<String, Status> statuses(final WorkspaceBuilder.Outcome outcome) {
        final Map<String, Status> result = new java.util.LinkedHashMap<>();
        outcome.modules().forEach(m -> result.put(m.module(), m.status()));
        return result;
    }

    private static Map<String, Status> all(final Status core, final Status api, final Status app) {
        final Map<String, Status> result = new java.util.LinkedHashMap<>();
        result.put("ws.core", core);
        result.put("ws.api", api);
        result.put("ws.app", app);
        return result;
    }

    // Order and class path

    @Test
    void buildsTheModulesInTheOrderOfTheirDependenciesAndTheyWorkTogether() throws Exception {
        final var outcome = build();
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(outcome));

        final List<URL> urls = new ArrayList<>();
        for (final var m : outcome.modules()) {
            urls.add(m.jar().toUri().toURL());
        }
        final Path libInCache = dir.resolve("cache/lib/lib/1/lib-1.jar");
        urls.add(libInCache.toUri().toURL());
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            assertEquals("app>api>core+lib|lib", loader.loadClass("ws.app.App").getMethod("text").invoke(null));
        }
    }

    @Test
    void workspaceOrderDoesNotMatterOnlyDependenciesDo() throws Exception {
        Files.writeString(projectFile, Files.readString(projectFile).replace("[\"core\", \"api\", \"app\"]", "[\"app\", \"api\", \"core\"]"));
        assertEquals(List.of("ws.core", "ws.api", "ws.app"), build().modules().stream().map(WorkspaceBuilder.ModuleOutcome::module).toList());
    }

    @Test
    void onlyTheModulesAskedForAndWhatTheyNeedAreBuilt() {
        final var outcome = build(WorkspaceBuilder.Options.defaults(), "ws.api");
        assertEquals(List.of("ws.core", "ws.api"), outcome.modules().stream().map(WorkspaceBuilder.ModuleOutcome::module).toList());
        assertFalse(Files.exists(workspace.resolve("app/target/nabu")));
        final var e = assertThrows(BuildException.class, () -> build(WorkspaceBuilder.Options.defaults(), "nope"));
        assertTrue(e.getMessage().contains("there is no module nope"), e.getMessage());
    }

    // Not building what did not change

    @Test
    void aSecondBuildDoesNothing() {
        build();
        final var outcome = build();
        assertEquals(all(Status.UP_TO_DATE, Status.UP_TO_DATE, Status.UP_TO_DATE), statuses(outcome));
        assertFalse(outcome.lockWritten());
    }

    @Test
    void aChangeInCoreBuildsWhatDependsOnIt() throws Exception {
        build();
        write(workspace.resolve("core/src/main/java/ws/core/Core.java"),
                "package ws.core; public class Core { public static String text() { return \"CORE+\" + lib.Util.text(); } }\n");
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(build()));
    }

    @Test
    void aChangeInTheLastModuleBuildsOnlyThatOne() throws Exception {
        build();
        write(workspace.resolve("app/src/main/java/ws/app/App.java"),
                "package ws.app; public class App { public static String text() { return \"APP\"; } }\n");
        assertEquals(all(Status.UP_TO_DATE, Status.UP_TO_DATE, Status.BUILT), statuses(build()));
    }

    @Test
    void aChangeThatGivesTheSameJarDoesNotBuildTheModulesThatDependOnIt() throws Exception {
        build();
        final Path core = workspace.resolve("core/src/main/java/ws/core/Core.java");
        Files.writeString(core, Files.readString(core) + "// a comment at the end changes no class\n");
        assertEquals(all(Status.BUILT, Status.UP_TO_DATE, Status.UP_TO_DATE), statuses(build()));
    }

    @Test
    void aDeletedJarIsBuiltAgain() throws Exception {
        final var first = build();
        Files.delete(first.modules().get(1).jar());
        assertEquals(all(Status.UP_TO_DATE, Status.BUILT, Status.UP_TO_DATE), statuses(build()));
    }

    @Test
    void aChangeOfModuleTomlBuildsTheModule() throws Exception {
        build();
        final Path toml = workspace.resolve("app/module.toml");
        Files.writeString(toml, Files.readString(toml).replace("version = \"1.0\"", "version = \"1.1\""));
        final var outcome = build();
        assertEquals(Status.BUILT, statuses(outcome).get("ws.app"));
        assertTrue(outcome.modules().get(2).jar().getFileName().toString().equals("ws.app-1.1.jar"));
    }

    // A module that does not build

    @Test
    void aBrokenModuleStopsTheBuildAndNamesItself() throws Exception {
        write(workspace.resolve("core/src/main/java/ws/core/Core.java"), "package ws.core;\npublic class Core { int x = \"no\"; }\n");
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().startsWith("ws.core:"), e.getMessage());
        assertFalse(Files.exists(workspace.resolve("api/target/nabu")), "api was not built");
    }

    // The lock

    @Test
    void theLockHoldsTheArtifactsOfEveryModuleWithTheirHash() throws Exception {
        final var outcome = build();
        assertTrue(outcome.lockWritten());
        final String lock = Files.readString(workspace.resolve("nabu.lock"));
        final String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(libJar));
        assertTrue(lock.contains("format 3"), lock);
        assertTrue(lock.contains("artifact lib:lib:1 compile " + sha + "\nby module\n"), lock);
        assertTrue(lock.contains("module ws.core\n"), lock);
        assertTrue(lock.contains("artifact lib:lib:1 compile " + sha), lock);
        assertTrue(lock.contains("module ws.app\n"), lock);
        assertEquals(1, lock.lines().filter(l -> l.startsWith("artifact ")).count(), "only core has an external dependency: " + lock);
    }

    @Test
    void withTheLockNothingIsResolvedAndTheRepositoryIsNotNeeded() throws Exception {
        build();
        try (Stream<Path> walk = Files.walk(repo)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
        // not even the repository is there any more: the lock and the local repository are enough, also offline
        assertEquals(all(Status.UP_TO_DATE, Status.UP_TO_DATE, Status.UP_TO_DATE),
                statuses(build(new WorkspaceBuilder.Options(true, false, null))));
    }

    @Test
    void aJarThatIsNotTheLockedOneIsRefused() throws Exception {
        build();
        final Path lockFile = workspace.resolve("nabu.lock");
        final String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(libJar));
        Files.writeString(lockFile, Files.readString(lockFile).replace(sha, "a".repeat(64)));
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("is not the file the lock has"), e.getMessage());
        assertTrue(e.getMessage().contains("--update"), e.getMessage());
    }

    @Test
    void aLockThatDoesNotFitModuleTomlIsOutOfDateUntilUpdated() throws Exception {
        build();
        publish("lib2", "lib2", "1", libJar, "");
        final Path toml = workspace.resolve("core/module.toml");
        Files.writeString(toml, Files.readString(toml) + "\"lib2:lib2\" = { version = \"1\" }\n");

        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("out of date for module ws.core"), e.getMessage());
        assertTrue(e.getMessage().contains("--update"), e.getMessage());

        final var outcome = build(new WorkspaceBuilder.Options(false, true, null));
        assertTrue(outcome.lockWritten());
        assertTrue(Files.readString(workspace.resolve("nabu.lock")).contains("artifact lib2:lib2:1 compile"));
        assertEquals(Status.BUILT, statuses(outcome).get("ws.core"));
        assertEquals(all(Status.UP_TO_DATE, Status.UP_TO_DATE, Status.UP_TO_DATE), statuses(build()));
    }

    private void bom(final String version, final String libVersion) throws Exception {
        publish("bom", "bom", version, new byte[0], "<packaging>pom</packaging><dependencyManagement><dependencies><dependency>"
                + "<groupId>lib</groupId><artifactId>lib</artifactId><version>" + libVersion + "</version></dependency></dependencies></dependencyManagement>");
    }

    @Test
    void aBomOfTheModuleGivesTheVersionAndTheLockKnowsWhenItChanges() throws Exception {
        bom("1", "1");
        Files.writeString(workspace.resolve("core/module.toml"), "[module]\nname = \"ws.core\"\nversion = \"1.0\"\n\n"
                + "[dependency-management]\nimport = [\"bom:bom:1\"]\n\n[dependencies]\n\"lib:lib\" = {}\n");
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(build()));
        assertTrue(Files.readString(workspace.resolve("nabu.lock")).contains("artifact lib:lib:1 compile"));

        // another BOM: the lock was made for the first one
        bom("2", "1");
        Files.writeString(workspace.resolve("core/module.toml"), Files.readString(workspace.resolve("core/module.toml")).replace("bom:bom:1", "bom:bom:2"));
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("out of date for module ws.core"), e.getMessage());
        assertEquals(Status.BUILT, statuses(build(new WorkspaceBuilder.Options(false, true, null))).get("ws.core"));
    }

    @Test
    void aBomOfTheProjectIsForEveryModule() throws Exception {
        bom("1", "1");
        Files.writeString(projectFile, Files.readString(projectFile) + "\n[dependency-management]\nimport = [\"bom:bom:1\"]\n");
        Files.writeString(workspace.resolve("core/module.toml"), "[module]\nname = \"ws.core\"\nversion = \"1.0\"\n\n[dependencies]\n\"lib:lib\" = {}\n");
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(build()));
    }

    @Test
    void aDependencyWithoutAVersionThatNothingManagesFailsTheBuildWithTheModule() throws Exception {
        Files.writeString(workspace.resolve("core/module.toml"), "[module]\nname = \"ws.core\"\nversion = \"1.0\"\n\n[dependencies]\n\"lib:lib\" = {}\n");
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().startsWith("ws.core: the dependency lib:lib names no version"), e.getMessage());
    }

    @Test
    void offlineWithoutALockOrALocalRepositoryIsAnErrorThatSaysSo() {
        final var e = assertThrows(BuildException.class, () -> builder().build(projectFile, List.of(), new WorkspaceBuilder.Options(true, false, null)));
        assertTrue(e.getMessage().contains("offline"), e.getMessage());
        assertTrue(e.getMessage().startsWith("ws.core:"), e.getMessage());
    }

    // What is wrong with the workspace

    @Test
    void modulesThatDependOnEachOtherInACycleAreRefused() throws Exception {
        Files.writeString(workspace.resolve("core/module.toml"), Files.readString(workspace.resolve("core/module.toml")) + "\"module:ws.app\" = {}\n");
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("cycle"), e.getMessage());
    }

    @Test
    void aJavaVersionThatTheModuleDoesNotSupportIsRefused() throws Exception {
        final Path toml = workspace.resolve("core/module.toml");
        Files.writeString(toml, Files.readString(toml) + "\n[java]\nmin = 99\n");
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("needs Java 99"), e.getMessage());
    }

    @Test
    void aProjectFileThatIsWrongIsReportedWithItsName() throws Exception {
        Files.writeString(projectFile, "[workspace]\nmembers = [\"core\"]\nmembres = 1\n");
        final var e = assertThrows(BuildException.class, this::build);
        assertTrue(e.getMessage().contains("unknown key"), e.getMessage());
        assertTrue(e.getMessage().contains("project.toml"), e.getMessage());
    }

    // The lock file as a file

    @Test
    void theLockFileIsWrittenAndReadBack() throws Exception {
        build();
        final Path file = workspace.resolve("nabu.lock");
        final var lock = LockFile.read(file);
        assertEquals(List.of("ws.core", "ws.api", "ws.app"), lock.modules().stream().map(LockFile.ModuleLock::name).toList());
        assertEquals(Files.readString(file), lock.format());
    }

    @Test
    void aLockFileThatIsWrongIsRefusedWithTheLine() throws Exception {
        final Path file = dir.resolve("bad.lock");
        final String sha = "0".repeat(64);
        for (final String text : List.of(
                "module a\ndeclared " + sha + "\n",                                        // no format line
                "format 5\n",                                                              // another format
                "format 1\nmodule a\n",                                                    // no declared
                "format 1\nmodule a\ndeclared nothex\n",
                "format 1\nartifact g:a:1 compile " + sha + "\n",                          // before a module
                "format 1\nmodule a\ndeclared " + sha + "\nartifact g:a compile " + sha + "\n",
                "format 1\nmodule a\ndeclared " + sha + "\nartifact g:a:1 compile short\n",
                "format 1\nsomething else\n")) {
            Files.writeString(file, text);
            assertThrows(BuildException.class, () -> LockFile.read(file), text);
        }
        Files.writeString(file, "format 1\nmodule a\ndeclared " + sha + "\nartifact g:a:1 compile " + sha + "\n");
        assertTrue(assertThrows(BuildException.class, () -> {
            Files.writeString(file, "format 1\nmodule a\ndeclared " + sha + "\n\nartifact g:a compile " + sha + "\n");
            LockFile.read(file);
        }).getMessage().contains("bad.lock:5:"));
    }

    @Test
    void classifiersAndExtensionsSurviveTheLock() throws Exception {
        final Path file = dir.resolve("x.lock");
        final String sha = "f".repeat(64);
        Files.writeString(file, "format 1\nmodule a\ndeclared " + sha + "\nartifact g:a:1:tests compile " + sha + "\nartifact g:b:2@zip runtime " + sha + "\n");
        final var artifacts = LockFile.read(file).module("a").artifacts();
        assertEquals("tests", artifacts.get(0).coordinates().classifier());
        assertEquals("zip", artifacts.get(1).coordinates().extension());
        assertEquals(Files.readString(file), LockFile.read(file).format().replace("# nabu.lock: written by nabu build. Commit it.\n", "")
                .replace("\nmodule a", "module a").replaceFirst("^", ""));
    }

    private static final String PIN_A = "a".repeat(40);
    private static final String PIN_B = "b".repeat(40);

    @Test
    void pinsAreReadWrittenSortedAndNeedFormat2() throws Exception {
        final Path file = dir.resolve("pins.lock");
        final String sha = "f".repeat(64);
        Files.writeString(file, "format 2\npin org.zeta " + PIN_A + "\npin org.alpha " + PIN_B + "\npin org.alpha " + PIN_A + "\nmodule a\ndeclared " + sha + "\n");
        final var lock = LockFile.read(file);
        assertEquals(List.of("org.alpha", "org.alpha", "org.zeta"), lock.pins().stream().map(LockFile.Pin::group).toList());
        assertEquals(List.of(PIN_A, PIN_B), lock.pinsOf("org.alpha"));
        assertEquals(List.of(), lock.pinsOf("org"), "a group is matched exactly");
        assertEquals("# nabu.lock: written by nabu build. Commit it.\nformat 2\npin org.alpha " + PIN_A + "\npin org.alpha " + PIN_B + "\npin org.zeta " + PIN_A
                + "\n\nmodule a\ndeclared " + sha + "\n", lock.format());

        // no pins: written exactly as before, format 1
        final var without = lock.withPins(List.of());
        assertTrue(without.format().contains("\nformat 1\n"));
        assertFalse(without.format().contains("pin "));
        // the same pin twice in the API is one; the pins survive a module being set
        final var again = without.withPins(List.of(new LockFile.Pin("g", PIN_A), new LockFile.Pin("g", PIN_A)));
        assertEquals(1, again.pins().size());
        assertEquals(1, again.with(new LockFile.ModuleLock("b", sha, List.of())).pins().size());
        assertEquals(2, again.with(new LockFile.ModuleLock("b", sha, List.of())).modules().size());
    }

    @Test
    void aPinThatIsWrongIsRefusedWithTheLine() throws Exception {
        final Path file = dir.resolve("badpin.lock");
        final String sha = "f".repeat(64);
        for (final String text : List.of(
                "format 1\npin org.a " + PIN_A + "\n",                                            // a pin needs format 2
                "pin org.a " + PIN_A + "\nformat 2\n",                                            // before the format line
                "format 2\nmodule a\ndeclared " + sha + "\npin org.a " + PIN_A + "\n",          // after a module
                "format 2\npin org.a " + PIN_A.substring(8) + "\n",                               // not a full fingerprint
                "format 2\npin org.a " + PIN_A.toUpperCase() + "\n",                              // not lower case
                "format 2\npin org.a bac30622339994c4\n",                                         // a short key id
                "format 2\npin org.a\n",
                "format 2\npin org.a " + PIN_A + " extra\n",
                "format 2\npin  " + PIN_A + "\n",
                "format 2\npin org.a " + PIN_A + "\npin org.a " + PIN_A + "\n",                  // twice
                "format 2\npin ../x " + PIN_A + "\n")) {
            Files.writeString(file, text);
            assertThrows(BuildException.class, () -> LockFile.read(file), text);
        }
        Files.writeString(file, "format 2\n\npin org.a " + PIN_A + "\npin org.b nothex\n");
        assertTrue(assertThrows(BuildException.class, () -> LockFile.read(file)).getMessage().contains("badpin.lock:4:"));
    }

    @Test
    void thePinsOfTheLockSurviveABuildThatWritesTheLockAgain() throws Exception {
        build();
        final Path lockFile = workspace.resolve("nabu.lock");
        LockFile.read(lockFile).withPins(List.of(new LockFile.Pin("lib", PIN_A), new LockFile.Pin("org.example", PIN_B))).write(lockFile);
        assertTrue(Files.readString(lockFile).contains("\nformat 3\npin lib "), "a lock with the graph stays format 3");
        assertEquals(all(Status.UP_TO_DATE, Status.UP_TO_DATE, Status.UP_TO_DATE), statuses(build()), "pins are not part of what the modules declare");

        // a resolve that writes the lock again
        publish("lib2", "lib2", "1", libJar, "");
        final Path toml = workspace.resolve("core/module.toml");
        Files.writeString(toml, Files.readString(toml) + "\"lib2:lib2\" = { version = \"1\" }\n");
        assertTrue(build(new WorkspaceBuilder.Options(false, true, null)).lockWritten());
        final var after = LockFile.read(lockFile);
        assertTrue(Files.readString(lockFile).contains("artifact lib2:lib2:1 compile"));
        assertEquals(List.of(new LockFile.Pin("lib", PIN_A), new LockFile.Pin("org.example", PIN_B)), after.pins());
    }

    // The security gate (Nabu Secure, issue 225)

    private static final String ADVISORY = """
            {"id":"GHSA-test-lib1-0001","summary":"lib:lib 1 is vulnerable","database_specific":{"severity":"HIGH"},
             "affected":[{"package":{"ecosystem":"Maven","name":"lib:lib"},"ranges":[{"type":"ECOSYSTEM","events":[{"introduced":"0"},{"fixed":"2"}]}]}]}""";

    private Path securityData(final Instant fetched) throws Exception {
        final Path record = dir.resolve("osv-record.json");
        Files.writeString(record, ADVISORY);
        final Path data = dir.resolve("secdata");
        new io.github.potjerodekool.nabu.security.osv.OsvStore(data).importOsv(record, "fixture", "", fetched);
        return data;
    }

    private WorkspaceBuilder.Outcome buildWithSecurity(final Path data, final WorkspaceBuilder.Options options) {
        return new WorkspaceBuilder(dir.resolve("cache"), new Transport.Default())
                .withSecurity(dir.resolve("home"), Map.of(), data).build(projectFile, List.of(), options);
    }

    private void policy(final String security) throws IOException {
        Files.writeString(projectFile, Files.readString(projectFile) + "\n" + security);
    }

    @Test
    void withoutASecurityPolicyTheGateDoesNothingEvenWithAVulnerableDependency() throws Exception {
        final var outcome = buildWithSecurity(securityData(Instant.now()), WorkspaceBuilder.Options.defaults());
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(outcome));
        assertFalse(Files.exists(workspace.resolve("target/nabu/security/last-gate.json")));
    }

    @Test
    void withoutASecurityPolicyASignatureThatContradictsAPinOfTheLockStillFailsTheBuild() throws Exception {
        // the key and the signature of jspecify: over the bytes of lib.jar that signature does not hold
        final Path keys = Path.of("../security-core/src/test/resources/keys");
        final String fingerprint = "41cd49b4ef5876f9e9f691dabac30622339994c4";
        Files.copy(keys.resolve("jspecify-1.0.0.jar.asc"), repo.resolve("lib/lib/1/lib-1.jar.asc"));
        final Path home = dir.resolve("home");
        new io.github.potjerodekool.nabu.security.supply.KeyStore(home).write(fingerprint, Files.readAllBytes(keys.resolve("jspecify.key.asc")));
        final var builder = new WorkspaceBuilder(home.resolve("repository"), new Transport.Default()).withSecurity(home, Map.of(), dir.resolve("secdata"));
        builder.build(projectFile, List.of(), WorkspaceBuilder.Options.defaults());   // nothing is pinned yet
        final Path lockFile = workspace.resolve("nabu.lock");
        LockFile.read(lockFile).withPins(List.of(new LockFile.Pin("lib", fingerprint))).write(lockFile);

        final var e = assertThrows(BuildException.class, () -> builder.build(projectFile, List.of(), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("does not match the key that nabu.lock pins"), e.getMessage());
        assertTrue(e.getMessage().contains("pkg:maven/lib/lib@1 does not hold: BAD_SIGNATURE"), e.getMessage());
    }

    @Test
    void withoutASecurityPolicyAToolLockThatCannotBeReadIsAWarningNotAFailure() throws Exception {
        Files.writeString(workspace.resolve("nabu.tools.lock"), "nonsense\n");
        final var outcome = buildWithSecurity(dir.resolve("secdata"), WorkspaceBuilder.Options.defaults());
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(outcome));
        assertTrue(outcome.warnings().stream().anyMatch(w -> w.startsWith("security: nabu.tools.lock")), outcome.warnings().toString());
    }

    @Test
    void aKnownVulnerabilityFailsTheBuildGateBeforeAnythingIsBuilt() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var e = assertThrows(BuildException.class, () -> buildWithSecurity(securityData(Instant.now()), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("the security gate of the build blocks (FAIL)"), e.getMessage());
        assertTrue(e.getMessage().contains("GHSA-test-lib1-0001"), e.getMessage());
        assertTrue(e.getMessage().contains("pkg:maven/lib/lib@1"), e.getMessage());
        assertTrue(e.getMessage().contains("Upgrade to 2 or later"), e.getMessage());
        assertFalse(Files.exists(workspace.resolve("core/target/nabu")), "nothing is compiled");
        assertTrue(Files.readString(workspace.resolve("target/nabu/security/last-gate.json")).contains("\"outcome\": \"FAIL\""));
    }

    @Test
    void theGateIsOnTheWayOfEveryCommandThatBuildsAlsoTest() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var data = securityData(Instant.now());
        assertThrows(BuildException.class, () -> buildWithSecurity(data, WorkspaceBuilder.Options.defaults().withTest()));
        assertThrows(BuildException.class, () -> buildWithSecurity(data, new WorkspaceBuilder.Options(true, false, false, null)));
        assertFalse(Files.exists(workspace.resolve("app/target/nabu")));
    }

    @Test
    void anAcceptedExceptionLetsTheBuildThroughWithAWarning() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var data = securityData(Instant.now());
        final var first = assertThrows(BuildException.class, () -> buildWithSecurity(data, WorkspaceBuilder.Options.defaults()));
        final var fingerprint = java.util.regex.Pattern.compile("\\[([0-9a-f]{12})\\]").matcher(first.getMessage());
        assertTrue(fingerprint.find());
        // the exception names the whole fingerprint: take it from the report that the gate wrote
        final var report = Files.readString(workspace.resolve("target/nabu/security/last-gate.json"));
        final var full = java.util.regex.Pattern.compile("\"fingerprint\": \"(" + fingerprint.group(1) + "[0-9a-f]{52})\"").matcher(report);
        assertTrue(full.find(), report);
        final var expires = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(30);
        policy("[[security.exceptions]]\nfingerprint = \"" + full.group(1) + "\"\nreason = \"no exploit path in our use\"\nowner = \"team-a\"\n"
                + "scope = \"project\"\nexpires = " + expires + "\n");

        final var outcome = buildWithSecurity(data, WorkspaceBuilder.Options.defaults());
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(outcome));
        assertTrue(outcome.warnings().stream().anyMatch(w -> w.contains("security: WARN: accepted") && w.contains("no exploit path in our use")
                && w.contains("team-a") && w.contains(expires.toString())), outcome.warnings().toString());
    }

    @Test
    void anExpiredExceptionDoesNotCountAndTheBuildFailsAgain() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var data = securityData(Instant.now());
        assertThrows(BuildException.class, () -> buildWithSecurity(data, WorkspaceBuilder.Options.defaults()));
        final var report = Files.readString(workspace.resolve("target/nabu/security/last-gate.json"));
        final var full = java.util.regex.Pattern.compile("\"fingerprint\": \"([0-9a-f]{64})\"").matcher(report);
        assertTrue(full.find());
        policy("[[security.exceptions]]\nfingerprint = \"" + full.group(1) + "\"\nreason = \"old\"\nowner = \"team-a\"\nscope = \"project\"\n"
                + "expires = " + java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(1) + "\n");
        final var e = assertThrows(BuildException.class, () -> buildWithSecurity(data, WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("exception expired"), e.getMessage());
        assertTrue(e.getMessage().contains("FAIL"), e.getMessage());
    }

    @Test
    void withoutVulnerabilityDataAMandatoryCheckIsIncompleteAndTheBuildFails() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var e = assertThrows(BuildException.class, () -> buildWithSecurity(dir.resolve("no-data"), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("blocks (INCOMPLETE)"), e.getMessage());
        assertTrue(e.getMessage().contains("nabu security update"), e.getMessage());
    }

    @Test
    void dataThatIsTooOldIsIncompleteToo() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final var e = assertThrows(BuildException.class,
                () -> buildWithSecurity(securityData(Instant.now().minusSeconds(31L * 86400)), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("days old, more than the 7 days"), e.getMessage());
    }

    @Test
    void aGateThatIsNotMandatoryReportsAndDoesNotStopTheBuild() throws Exception {
        policy("[security.gates.build]\nmandatory = false\n");
        final var outcome = buildWithSecurity(securityData(Instant.now()), WorkspaceBuilder.Options.defaults());
        assertEquals(all(Status.BUILT, Status.BUILT, Status.BUILT), statuses(outcome));
        assertTrue(outcome.warnings().stream().anyMatch(w -> w.contains("FAIL") && w.contains("GHSA-test-lib1-0001")), outcome.warnings().toString());
    }

    @Test
    void aFixedVersionPassesWithoutAWarning() throws Exception {
        policy("[security]\nprofile = \"standard\"\n");
        final Path record = dir.resolve("osv-record.json");
        Files.writeString(record, ADVISORY.replace("{\"fixed\":\"2\"}", "{\"fixed\":\"1\"}"));
        final Path data = dir.resolve("secdata");
        new io.github.potjerodekool.nabu.security.osv.OsvStore(data).importOsv(record, "fixture", "", Instant.now());
        final var outcome = buildWithSecurity(data, WorkspaceBuilder.Options.defaults());
        // the only thing said is what an ordinary build leaves out
        assertTrue(outcome.warnings().stream().filter(w -> w.startsWith("security:")).allMatch(w -> w.contains("not run by this build: ")),
                outcome.warnings().toString());
    }

    @Test
    void aPolicyThatCannotBeReadStopsTheBuildAndIsNotTakenForNoPolicy() throws Exception {
        policy("[security]\nbogus = 1\n");
        final var e = assertThrows(BuildException.class, () -> buildWithSecurity(securityData(Instant.now()), WorkspaceBuilder.Options.defaults()));
        assertTrue(e.getMessage().startsWith("security: "), e.getMessage());
        assertTrue(e.getMessage().contains("bogus"), e.getMessage());
    }

    @Test
    void switchingTheCheckOffIsAPolicyChangeAndIsSaidInTheBuild() throws Exception {
        policy("[security.analysis]\ndependency-scan = false\n");
        final var outcome = buildWithSecurity(dir.resolve("no-data"), WorkspaceBuilder.Options.defaults());
        assertTrue(outcome.warnings().stream().anyMatch(w -> w.contains("switched off") && w.contains("analysis.dependency-scan")), outcome.warnings().toString());
    }
}
