package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.Module;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

class ModuleBuilderTest {

    @TempDir
    Path dir;

    private int counter;

    /** Writes a module: its module.toml and the files, given as path/content pairs. */
    private Module module(final String name, final String extraToml, final String... files) throws IOException {
        final Path root = Files.createDirectories(dir.resolve("m" + counter++ + "-" + name));
        Files.writeString(root.resolve("module.toml"), "[module]\nname = \"" + name + "\"\nversion = \"1.0\"\n" + extraToml);
        for (int i = 0; i < files.length; i += 2) {
            final Path file = root.resolve(files[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, files[i + 1]);
        }
        return Parser.parseModule(root.resolve("module.toml"));
    }

    private static String hello(final String pkg, final String text) {
        return "package " + pkg + ";\npublic class Hello { public static String text() { return \"" + text + "\"; } }\n";
    }

    private static Object call(final Path jar, final String className, final String method, final Path... more) throws Exception {
        final List<URL> urls = new ArrayList<>();
        urls.add(jar.toUri().toURL());
        for (final Path p : more) {
            urls.add(p.toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(URL[]::new), ModuleBuilderTest.class.getClassLoader())) {
            return loader.loadClass(className).getMethod(method).invoke(null);
        }
    }

    private static List<String> entries(final Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            return Collections.list(file.entries()).stream().map(e -> e.getName()).toList();
        }
    }

    @Test
    void buildsAJavaModuleIntoClassesAndAJar() throws Exception {
        final Module m = module("com.example.hello", "", "src/main/java/a/Hello.java", hello("a", "hello"));
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());

        assertEquals("java", result.language());
        assertEquals(1, result.sourceFiles());
        assertTrue(Files.isRegularFile(result.classes().resolve("a/Hello.class")));
        assertEquals(m.directory().resolve("target/nabu/com.example.hello-1.0.jar").toAbsolutePath().normalize(), result.jar().toAbsolutePath().normalize());
        assertEquals(List.of("META-INF/", "META-INF/MANIFEST.MF", "a/", "a/Hello.class"), entries(result.jar()));
        assertEquals("hello", call(result.jar(), "a.Hello", "text"));
    }

    @Test
    void theManifestHasTheMainClassAndTheVersion() throws Exception {
        final Module m = module("app", "",
                "src/main/java/a/Main.java", "package a; public class Main { public static void main(String[] args) { } }\n");
        // main belongs to the [module] table, which module() writes first: write the file again
        final Path toml = m.directory().resolve("module.toml");
        Files.writeString(toml, "[module]\nname = \"app\"\nversion = \"1.0\"\nmain = \"a.Main\"\n");
        final var result = new ModuleBuilder().build(Parser.parseModule(toml), List.of(), ModuleBuilder.Options.defaults());
        try (JarFile jar = new JarFile(result.jar().toFile())) {
            assertEquals("a.Main", jar.getManifest().getMainAttributes().getValue("Main-Class"));
            assertEquals("1.0", jar.getManifest().getMainAttributes().getValue("Implementation-Version"));
            assertEquals("app", jar.getManifest().getMainAttributes().getValue("Implementation-Title"));
        }
    }

    @Test
    void aMainClassThatWasNotBuiltIsAnError() throws Exception {
        final Module m = module("app", "", "src/main/java/a/Hello.java", hello("a", "x"));
        final Path toml = m.directory().resolve("module.toml");
        Files.writeString(toml, "[module]\nname = \"app\"\nversion = \"1.0\"\nmain = \"a.Nope\"\n");
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(Parser.parseModule(toml), List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("main class a.Nope was not built"), e.getMessage());
    }

    @Test
    void theJarOfAnotherModuleIsOnTheClassPath() throws Exception {
        final Module lib = module("lib", "", "src/main/java/lib/Hello.java", hello("lib", "from lib"));
        final var libResult = new ModuleBuilder().build(lib, List.of(), ModuleBuilder.Options.defaults());
        final Module app = module("app", "", "src/main/java/app/Use.java",
                "package app; public class Use { public static String text() { return lib.Hello.text() + \" and app\"; } }\n");

        final var appResult = new ModuleBuilder().build(app, List.of(libResult.jar()), ModuleBuilder.Options.defaults());
        assertEquals("from lib and app", call(appResult.jar(), "app.Use", "text", libResult.jar()));

        // without it the build fails and names the file, the line and the symbol
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(app, List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("src/main/java/app/Use.java:1: error:"), e.getMessage());
        assertTrue(e.getMessage().contains("lib"), e.getMessage());
    }

    @Test
    void aCompileErrorStopsTheBuildAndLeavesNothingBehind() throws Exception {
        final Module m = module("bad", "", "src/main/java/a/Bad.java", "package a;\npublic class Bad {\n  int x = \"no\";\n}\n");
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().startsWith("bad: 1 error in the Java sources:"), e.getMessage());
        assertTrue(e.getMessage().contains("src/main/java/a/Bad.java:3: error:"), e.getMessage());
        assertFalse(Files.exists(m.directory().resolve("target/nabu/bad-1.0.jar")));
    }

    @Test
    void whatAnEarlierBuildLeftInClassesIsGone() throws Exception {
        final Module m = module("m", "", "src/main/java/a/Hello.java", hello("a", "x"));
        final Path stale = Files.createDirectories(m.directory().resolve("target/nabu/classes/old")).resolve("Stale.class");
        Files.writeString(stale, "left over");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertFalse(Files.exists(stale));
        assertEquals(List.of("META-INF/", "META-INF/MANIFEST.MF", "a/", "a/Hello.class"), entries(result.jar()));
    }

    @Test
    void resourcesAreCopiedIntoTheClassesAndTheJar() throws Exception {
        final Module m = module("res", "", "src/main/java/a/Hello.java", hello("a", "x"),
                "src/main/resources/app.properties", "k=v\n", "src/main/resources/META-INF/services/x.Y", "a.Hello\n");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertEquals("k=v\n", Files.readString(result.classes().resolve("app.properties")));
        final var entries = entries(result.jar());
        assertTrue(entries.contains("app.properties"), entries.toString());
        assertTrue(entries.contains("META-INF/services/x.Y"), entries.toString());
        assertEquals("META-INF/", entries.get(0));
        assertEquals("META-INF/MANIFEST.MF", entries.get(1));
    }

    @Test
    void theJarIsTheSameBytesEveryTime() throws Exception {
        final Module m = module("same", "", "src/main/java/a/Hello.java", hello("a", "x"), "src/main/java/a/Other.java",
                "package a; public class Other { }\n", "src/main/resources/r.txt", "r\n");
        final var first = Files.readAllBytes(new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()).jar());
        Thread.sleep(1100); // the time of the files and of the build is different now
        final var second = Files.readAllBytes(new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()).jar());
        assertArrayEquals(first, second);
    }

    @Test
    void theReleaseIsTheMinimumOfTheModuleOrWhatIsAsked() throws Exception {
        final Module m = module("rel", "\n[java]\nmin = 21\n", "src/main/java/a/Hello.java", hello("a", "x"));
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertEquals(65, majorVersion(result.classes().resolve("a/Hello.class")));

        final var older = new ModuleBuilder().build(m, List.of(), new ModuleBuilder.Options(17));
        assertEquals(61, majorVersion(older.classes().resolve("a/Hello.class")));
    }

    private static int majorVersion(final Path classFile) throws IOException {
        final byte[] bytes = Files.readAllBytes(classFile);
        return ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
    }

    @Test
    void aReleaseTheJdkDoesNotHaveIsAnErrorThatSaysSo() throws Exception {
        final Module m = module("future", "", "src/main/java/a/Hello.java", hello("a", "x"));
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), new ModuleBuilder.Options(99)));
        assertTrue(e.getMessage().contains("99"), e.getMessage());
    }

    @Test
    void warningsAreReturnedNotFatal() throws Exception {
        final Module m = module("warn", "", "src/main/java/a/W.java",
                "package a;\npublic class W { @Deprecated(forRemoval = true) static void old() { } static void use() { old(); } }\n");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertTrue(Files.isRegularFile(result.jar()));
    }

    // What is not supported is said

    @Test
    void aModuleWithBothLanguagesIsCompiledByTheNabuCompiler() throws Exception {
        // Nabu uses Java (Greeter) and Java uses Nabu (Main uses Dog)
        final Module m = module("mixed", "",
                "src/main/java/a/Greeter.java", "package a;\npublic class Greeter { public static String greet(String who) { return \"Hello \" + who; } }\n",
                "src/main/nabu/b/Dog.nabu", "package b;\n\npublic class Dog {\n\n    public static fun talk(): java.lang.String {\n        return a.Greeter.greet(\"dog\");\n    }\n}\n",
                "src/main/java/a/Main.java", "package a;\npublic class Main { public static String run() { return b.Dog.talk() + \"!\"; } }\n");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertEquals("mixed", result.language());
        assertEquals(3, result.sourceFiles());
        assertEquals("Hello dog", call(result.jar(), "b.Dog", "talk"));
        assertEquals("Hello dog!", call(result.jar(), "a.Main", "run"));
    }

    @Test
    void aMistakeInTheJavaSourcesOfAMixedModuleIsReported() throws Exception {
        final Module m = module("mixed.bad", "",
                "src/main/java/a/Bad.java", "package a;\npublic class Bad { int f() { return \"text\"; } }\n",
                "src/main/nabu/b/Dog.nabu", "package b;\npublic class Dog { }\n");
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().startsWith("mixed.bad:"), e.getMessage());
    }

    @Test
    void aModuleWithoutSourcesIsRefused() throws Exception {
        final Module m = module("empty", "");
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().contains("no .java or .nabu sources"), e.getMessage());
    }

    @Test
    void aModuleWithAModuleInfoIsCompiledAsAModule() throws Exception {
        final Module m = module("jpms", "", "src/main/java/module-info.java", "module jpms { requires java.logging; exports a; }\n",
                "src/main/java/a/Hello.java", hello("a", "x"));

        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());

        assertTrue(Files.isRegularFile(result.classes().resolve("module-info.class")));
    }

    @Test
    void aModuleInfoNextToNabuSourcesIsRefused() throws Exception {
        final Module m = module("jpms", "", "src/main/java/module-info.java", "module jpms { }\n", "src/main/nabu/a/Hello.nabu", "package a;\n");

        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()));

        assertTrue(e.getMessage().contains("only Java sources"), e.getMessage());
    }

    @Test
    void aCopyEntryPutsTheNamedFilesInTheirOwnDirectory() throws Exception {
        final Module m = module("copy", "[[copy]]\nfrom = \"c\"\ninto = \"nabu/runtime\"\ninclude = [\"a.c\", \"gc/**\"]\n",
                "src/main/java/a/Hello.java", hello("a", "x"), "c/a.c", "a", "c/gc/b.c", "b", "c/other.c", "o");

        final var classes = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()).classes();

        assertTrue(Files.isRegularFile(classes.resolve("nabu/runtime/a.c")));
        assertTrue(Files.isRegularFile(classes.resolve("nabu/runtime/gc/b.c")));
        assertFalse(Files.exists(classes.resolve("nabu/runtime/other.c")));
    }

    @Test
    void theSourceDirectoriesComeFromTheModuleFile() throws Exception {
        final Module m = module("custom", "\n[sources]\nmain = [\"code\", \"generated\"]\n", "code/a/Hello.java", hello("a", "x"),
                "generated/b/Gen.java", "package b; public class Gen { }\n", "src/main/java/ignored/Ignored.java", "package ignored; public class Ignored { }\n");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertEquals(2, result.sourceFiles());
        assertTrue(entries(result.jar()).contains("b/Gen.class"));
        assertFalse(entries(result.jar()).contains("ignored/Ignored.class"));
    }

    // Nabu sources

    @Test
    void aNabuModuleIsCompiledByTheNabuCompiler() throws Exception {
        final Module m = module("nabu.hello", "", "src/main/nabu/b/Dog.nabu",
                "package b;\n\npublic class Dog {\n\n    public static fun talk(): java.lang.String {\n        return \"Bark!\";\n    }\n}\n");
        final var result = new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults());
        assertEquals("nabu", result.language());
        assertTrue(Files.isRegularFile(result.classes().resolve("b/Dog.class")), entries(result.jar()).toString());
        assertEquals("Bark!", call(result.jar(), "b.Dog", "talk"));
    }

    @Test
    void aMistakeInNabuSourcesIsReported() throws Exception {
        final Module m = module("nabu.bad", "", "src/main/nabu/b/Bad.nabu", "package b;\n\npublic class Bad {\n    fun f(): int {\n        return \"text\";\n    }\n}\n");
        final var e = assertThrows(BuildException.class, () -> new ModuleBuilder().build(m, List.of(), ModuleBuilder.Options.defaults()));
        assertTrue(e.getMessage().startsWith("nabu.bad:"), e.getMessage());
    }
}
