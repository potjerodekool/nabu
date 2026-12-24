package io.github.potjerodekool.nabu.compiler.extension;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A processor that brings Bouncy Castle gets its own copy; everything else is the parent's first, as it always was. */
class ProcessorClassLoaderTest {

    @TempDir
    Path dir;

    /** A jar with the classes {@code org.bouncycastle.Lib} and {@code other.Lib}, whose {@code id()} says which jar they came from. */
    private URL jar(final String id, final boolean withBouncyCastle) throws Exception {
        final var sources = Files.createDirectories(dir.resolve("src-" + id));
        final var out = Files.createDirectories(dir.resolve("classes-" + id));
        final var files = new java.util.ArrayList<String>();
        for (final var name : new String[]{"other.Lib", "org.bouncycastle.Lib"}) {
            if (name.startsWith("org") && !withBouncyCastle) {
                continue;
            }
            final var file = sources.resolve(name.replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "package " + name.substring(0, name.lastIndexOf('.')) + "; public class Lib { public static String id() { return \"" + id + "\"; } }");
            files.add(file.toString());
        }
        final var args = new java.util.ArrayList<String>(java.util.List.of("-d", out.toString()));
        args.addAll(files);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        final var jar = dir.resolve(id + ".jar");
        try (var o = new JarOutputStream(Files.newOutputStream(jar)); var walk = Files.walk(out)) {
            for (final var path : walk.filter(Files::isRegularFile).toList()) {
                o.putNextEntry(new JarEntry(out.relativize(path).toString().replace('\\', '/')));
                o.write(Files.readAllBytes(path));
                o.closeEntry();
            }
        }
        return jar.toUri().toURL();
    }

    private static String id(final ClassLoader loader, final String name) throws Exception {
        return (String) loader.loadClass(name).getMethod("id").invoke(null);
    }

    @Test
    void theProcessorGetsItsOwnCopyOfWhatItBringsAndNabusOfWhatItDoesNot() throws Exception {
        try (var parent = new URLClassLoader(new URL[]{jar("nabu", true)}, null);
             var loader = new ProcessorClassLoader(new URL[]{jar("processor", true)}, parent)) {
            assertEquals("processor", id(loader, "org.bouncycastle.Lib"), "the copy that the processor was locked to");
            assertEquals("processor", id(loader, "other.Lib"), "any library that is not the JDK or the API of Nabu");
            assertEquals(loader.loadClass("org.bouncycastle.Lib"), loader.loadClass("org.bouncycastle.Lib"), "loaded once");
        }
    }

    @Test
    void aProcessorWithoutBouncyCastleGetsTheOneOfNabu() throws Exception {
        try (var parent = new URLClassLoader(new URL[]{jar("nabu", true)}, null);
             var loader = new ProcessorClassLoader(new URL[]{jar("processor", false)}, parent)) {
            assertEquals("nabu", id(loader, "org.bouncycastle.Lib"), "not brought: the one of Nabu");
            assertEquals("processor", id(loader, "other.Lib"));
        }
    }

    @Test
    void everyLibraryOfTheProcessorIsItsOwnExceptTheJdkAndTheApiOfNabu() throws Exception {
        final var own = new String[]{"org.bouncycastle.Lib", "org.objectweb.asm.Lib", "org.objectweb.asm.tree.Lib", "org.antlr.v4.Lib", "picocli.Lib", "com.google.Lib", "other.Lib"};
        final var shared = new String[]{"javax.shared.Lib", "io.github.potjerodekool.nabu.Lib", "io.github.potjerodekool.compiler.api.Lib", "com.sun.shared.Lib", "org.w3c.shared.Lib"};
        final var all = java.util.stream.Stream.concat(java.util.Arrays.stream(own), java.util.Arrays.stream(shared)).toArray(String[]::new);
        try (var parent = new URLClassLoader(new URL[]{libs("nabu", all)}, null);
             var loader = new ProcessorClassLoader(new URL[]{libs("processor", all)}, parent)) {
            for (final var name : own) {
                assertEquals("processor", id(loader, name), name);
            }
            for (final var name : shared) {
                assertEquals("nabu", id(loader, name), name + " is one class for Nabu and the processor");
            }
        }
    }

    /** A jar with a class {@code Lib} with {@code id()} for each of the names. */
    private URL libs(final String id, final String... names) throws Exception {
        final var out = Files.createDirectories(dir.resolve("libs-classes-" + id));
        final var sources = Files.createDirectories(dir.resolve("libs-src-" + id));
        final var args = new java.util.ArrayList<String>(java.util.List.of("-d", out.toString()));
        for (final var name : names) {
            final var file = sources.resolve(name.replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, "package " + name.substring(0, name.lastIndexOf('.')) + "; public class Lib { public static String id() { return \"" + id + "\"; } }");
            args.add(file.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        final var jar = dir.resolve("libs-" + id + ".jar");
        try (var o = new JarOutputStream(Files.newOutputStream(jar)); var walk = Files.walk(out)) {
            for (final var path : walk.filter(Files::isRegularFile).toList()) {
                o.putNextEntry(new JarEntry(out.relativize(path).toString().replace('\\', '/')));
                o.write(Files.readAllBytes(path));
                o.closeEntry();
            }
        }
        return jar.toUri().toURL();
    }

    /** A jar with the given entries (name, text). */
    private URL resources(final String id, final String... entries) throws Exception {
        final var jar = dir.resolve("res-" + id + ".jar");
        try (var o = new JarOutputStream(Files.newOutputStream(jar))) {
            for (int i = 0; i < entries.length; i += 2) {
                o.putNextEntry(new JarEntry(entries[i]));
                o.write(entries[i + 1].getBytes(java.nio.charset.StandardCharsets.UTF_8));
                o.closeEntry();
            }
        }
        return jar.toUri().toURL();
    }

    private static java.util.List<String> texts(final java.util.Enumeration<URL> urls) throws IOException {
        final var result = new java.util.ArrayList<String>();
        while (urls.hasMoreElements()) {
            final var connection = urls.nextElement().openConnection();
            connection.setUseCaches(false);   // a cached jar stays open, and a temporary directory with an open jar cannot be removed on Windows
            try (var in = connection.getInputStream()) {
                result.add(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip());
            }
        }
        return result;
    }

    @Test
    void resourcesAndServicesOfALibraryTheProcessorBringsAreItsOwnButTheSharedOnesAreListedAsBefore() throws Exception {
        final var service = "META-INF/services/org.example.lib.Provider";
        final var processors = "META-INF/services/javax.annotation.processing.Processor";
        try (var parent = new URLClassLoader(new URL[]{resources("nabu", "lib.properties", "nabu", service, "nabu.Provider", processors, "nabu.Processor", "only-nabu.txt", "nabu")}, null);
             var loader = new ProcessorClassLoader(new URL[]{resources("processor", "lib.properties", "processor", service, "processor.Provider", processors, "processor.Processor")}, parent)) {
            // a resource that the processor has is its own, and the one of Nabu is not listed next to it
            try (var in = loader.getResourceAsStream("lib.properties")) {
                assertEquals("processor", new String(in.readAllBytes()).strip());
            }
            assertEquals(java.util.List.of("processor"), texts(loader.getResources("lib.properties")));
            // the providers of a library that the processor brings are its own
            assertEquals(java.util.List.of("processor.Provider"), texts(loader.getResources(service)));
            // what only Nabu has is still found
            assertEquals("nabu", texts(java.util.Collections.enumeration(java.util.List.of(loader.getResource("only-nabu.txt")))).get(0));
            // the processors of a service of the JDK are those of Nabu and the processor, the parent first as before
            assertEquals(java.util.List.of("nabu.Processor", "processor.Processor"), texts(loader.getResources(processors)));
            assertEquals(null, loader.getResource("nobody.txt"));
            // the class files of the JDK are the JDK's
            assertEquals(true, loader.getResource("java/lang/Object.class") != null);
        }
    }

    @Test
    void aMissingClassIsStillAnError() throws Exception {
        try (var loader = new ProcessorClassLoader(new URL[]{jar("processor", true)}, null)) {
            org.junit.jupiter.api.Assertions.assertThrows(ClassNotFoundException.class, () -> loader.loadClass("org.bouncycastle.Nothing"));
        }
    }
}
