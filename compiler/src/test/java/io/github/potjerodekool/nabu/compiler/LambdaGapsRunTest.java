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
class LambdaGapsRunTest {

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
    void anExpressionLambdaWithAnArrayAssignmentBody() throws Exception {
        final var cls = compileAndLoad("Lam1", """
                package mini;
                public class Lam1 {
                    static int work(int i) { return i * 2; }
                    public static int run() {
                        final int[] results = new int[3];
                        final int id = 2;
                        Runnable r = () -> results[id] = work(id);
                        r.run();
                        return results[2];
                    }
                }
                """);
        assertEquals(4, cls.getMethod("run").invoke(null));
    }

    @Test
    void aWildcardFunctionResultIsCastToTheTypeArgument() throws Exception {
        final var cls = compileAndLoad("Lam2", """
                package mini;
                import java.util.function.Function;
                public class Lam2 {
                    static class Box<T> {
                        final T v;
                        Box(T v) { this.v = v; }
                        Box<T> with(Function<? super T, ? extends T> f) { return new Box<>(f.apply(v)); }
                    }
                    public static int run() {
                        Box<Integer> b = new Box<>(20);
                        return b.with(x -> x + 1).v;
                    }
                }
                """);
        assertEquals(21, cls.getMethod("run").invoke(null));
    }

    @Test
    void aWildcardFunctionResultIsUnboxedAndPassedOn() throws Exception {
        final var cls = compileAndLoad("Lam3", """
                package mini;
                import java.util.function.Function;
                public class Lam3 {
                    static class Num {
                        final int n;
                        Num(int n) { this.n = n; }
                    }
                    static Num make(Function<? super Integer, ? extends Integer> f) {
                        return new Num(f.apply(5));
                    }
                    static <T extends Number> int twice(Function<? super T, ? extends T> f, T t) {
                        return f.apply(t).intValue() * 2;
                    }
                    public static int run() {
                        int a = make(x -> x + 1).n;
                        int b = twice(x -> x, 4);
                        return a * 100 + b;
                    }
                }
                """);
        assertEquals(608, cls.getMethod("run").invoke(null));
    }

    @Test
    void aLambdaWithAnArrayAssignmentBodyInAThread() throws Exception {
        final var cls = compileAndLoad("Lam4", """
                package mini;
                public class Lam4 {
                    static int work(int i) { return i * 3; }
                    public static int run() throws Exception {
                        final int[] results = new int[2];
                        final Thread[] threads = new Thread[2];
                        for (int t = 0; t < 2; t++) {
                            final int id = t;
                            threads[t] = new Thread(() -> results[id] = work(id + 1));
                            threads[t].start();
                        }
                        for (Thread th : threads) th.join();
                        return results[0] * 10 + results[1];
                    }
                }
                """);
        assertEquals(36, cls.getMethod("run").invoke(null));
    }
}
