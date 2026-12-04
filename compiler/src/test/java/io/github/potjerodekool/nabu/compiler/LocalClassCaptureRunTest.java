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
 * Lokale klassen (JLS 14.3) die lokale variabelen en parameters van de omsluitende methode vangen.
 */
class LocalClassCaptureRunTest {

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
    void localClassCapturesParameterAndLocal() throws Exception {
        final var cls = compileAndLoad("Cap1", """
                package mini;
                public class Cap1 {
                    public static int run(final int add) {
                        final int base = 40;
                        final String name = "ab";
                        class Adder {
                            int total() { return base + add + name.length(); }
                        }
                        return new Adder().total();
                    }
                }
                """);
        assertEquals(45, cls.getMethod("run", int.class).invoke(null, 3));
    }

    @Test
    void localClassWithConstructorsAndDelegation() throws Exception {
        final var cls = compileAndLoad("Cap2", """
                package mini;
                public class Cap2 {
                    public static int run(final int base) {
                        class Counter {
                            final int start;
                            Counter() { this(10); }
                            Counter(int start) { this.start = start; }
                            int value() { return base + start; }
                            Counter next() { return new Counter(start + 1); }
                        }
                        return new Counter().next().value() + new Counter(1).value();
                    }
                }
                """);
        // base 100: (100 + 11) + (100 + 1)
        assertEquals(212, cls.getMethod("run", int.class).invoke(null, 100));
    }

    @Test
    void localClassInInstanceMethodCapturesAndReadsField() throws Exception {
        final var cls = compileAndLoad("Cap3", """
                package mini;
                public class Cap3 {
                    int field = 7;
                    public int run(final int x) {
                        class Local {
                            int get() { return x * 2 + field; }
                        }
                        return new Local().get();
                    }
                }
                """);
        assertEquals(27, cls.getMethod("run", int.class).invoke(cls.getDeclaredConstructor().newInstance(), 10));
    }

    @Test
    void anonymousClassInsideLocalClassCapturesToo() throws Exception {
        final var cls = compileAndLoad("Cap4", """
                package mini;
                import java.util.function.IntSupplier;
                public class Cap4 {
                    public static int run(final int x) {
                        class Outer {
                            int get() {
                                IntSupplier s = new IntSupplier() {
                                    public int getAsInt() { return x + 1; }
                                };
                                return s.getAsInt();
                            }
                        }
                        return new Outer().get();
                    }
                }
                """);
        assertEquals(6, cls.getMethod("run", int.class).invoke(null, 5));
    }
}
