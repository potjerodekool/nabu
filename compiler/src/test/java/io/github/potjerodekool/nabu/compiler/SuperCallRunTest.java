package io.github.potjerodekool.nabu.compiler;

import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.CompilerOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Anonieme klassen (JLS §15.9.5) via de ASM-backend: een interface-implementatie
 * in een veld-initializer die een veld van de omsluitende instantie leest, en een
 * anonieme subklasse met super-constructorargumenten die een parameter vangt.
 */
class SuperCallRunTest {

    @TempDir
    Path tempDir;

    private Class<?> compileAndLoad(final String className, final String code) throws Exception {
        final var srcDir = tempDir.resolve("src");
        final var javaFile = srcDir.resolve("mini/" + className + ".java");
        Files.createDirectories(javaFile.getParent());
        Files.writeString(javaFile, code);

        final var outDir = tempDir.resolve("out");
        final var rootPath = "C:\\projects\\nabu\\compiler";
        final var options = new CompilerOptions.CompilerOptionsBuilder()
                .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, "true")
                .option(CompilerOption.SYSTEM, rootPath + "\\src\\test\\resources")
                .option(CompilerOption.SOURCE_PATH, srcDir.toString())
                .option(CompilerOption.CLASS_OUTPUT, outDir.toString())
                .option(CompilerOption.SOURCE_OUTPUT, tempDir.resolve("gen").toString())
                .option(CompilerOption.BACKEND, "ASM")
                .option(CompilerOption.INCREMENTAL, "false")
                .build();

        final var compiler = new NabuCompiler();
        final var errors = new AtomicInteger();
        final var messages = new java.util.ArrayList<String>();
        compiler.setListener(d -> {
            if (d.getKind().name().equals("ERROR")) {
                errors.incrementAndGet();
                messages.add(d.getMessage(java.util.Locale.ROOT).toString());
            }
        });
        final var rc = compiler.compile(options);
        assertEquals(0, errors.get(), String.join("\n", messages));
        assertEquals(0, rc, String.join("\n", messages));

        final var loader = new URLClassLoader(new java.net.URL[]{outDir.toUri().toURL()},
                getClass().getClassLoader());
        return loader.loadClass("mini." + className);
    }

    @Test
    void superCallRunsTheMethodOfTheSuperclassAlsoWithFBoundedGenerics() throws Exception {
        final var cls = compileAndLoad("Sup1", """
                package mini;
                public class Sup1 {
                    static class A { }
                    static class D extends A { }
                    static abstract class P<C extends A, B extends P<C, B>> {
                        int total;
                        protected B fill(C instance) { total += 1; return self(); }
                        protected abstract B self();
                    }
                    static class Q<C extends D, B extends Q<C, B>> extends P<C, B> {
                        protected B fill(C instance) { super.fill(instance); total += 10; return self(); }
                        protected B self() { return null; }
                    }
                    static class Impl extends Q<D, Impl> {
                        protected Impl self() { return this; }
                    }
                    public static int run() {
                        Impl i = new Impl();
                        i.fill(new D());
                        return i.total;
                    }
                }
                """);
        assertEquals(11, cls.getMethod("run").invoke(null));
    }
}
