package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.compiler.NabuCompiler;
import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.CompilerOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code String.intern}: the literals of the program (also those of a library) are the canonical instances of their text,
 * a String that is made at run time interns to the literal, and otherwise to the first one that was interned.
 */
class StringInternE2eIT {

    @TempDir
    Path tempDir;

    @Test
    void internGivesTheCanonicalInstance() throws Exception {
        NativeToolchain.assumeGcc();
        var root = new File(".").getAbsoluteFile();
        while (!root.isDirectory() || !"nabu".equals(root.getName())) root = root.getParentFile();

        final Path libSrc = tempDir.resolve("libsrc/lib");
        Files.createDirectories(libSrc);
        Files.writeString(libSrc.resolve("Names.java"), """
                package lib;
                public class Names {
                    public static String shared() {
                        return "shared literal";
                    }
                }
                """);
        final Path libClasses = tempDir.resolve("libclasses");
        Files.createDirectories(libClasses);
        final int javac = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", libClasses.toString(),
                libSrc.resolve("Names.java").toString());
        assertEquals(0, javac);

        final Path srcDir = tempDir.resolve("src");
        Files.createDirectories(srcDir.resolve("app"));
        Files.writeString(srcDir.resolve("app/Main.java"), """
                package app;

                public class Main {
                    private static String built(String a, String b) {
                        return new StringBuilder(a).append(b).toString();
                    }

                    public static void main(String[] args) throws Exception {
                        // a copy and a built String intern to the literal, which is another object than they are
                        String copy = new String("hello");
                        System.out.println((copy != "hello") + " " + (copy.intern() == "hello") + " "
                                + (built("hel", "lo").intern() == "hello") + " " + (new String("").intern() == ""));
                        // a literal of a library, and characters outside Latin-1
                        System.out.println((built("shared ", "literal").intern() == lib.Names.shared()) + " "
                                + (built("\u03b1", "\u03b2").intern() == "\u03b1\u03b2") + " "
                                + ("hello".intern() == "hello"));
                        // a text without a literal: the first one that is interned is canonical
                        String first = built("only ", args.length + " at run time");
                        String second = built("only ", args.length + " at run time");
                        System.out.println((first.intern() == first && second.intern() == first) + " " + (second == first));
                        // many Strings from threads (the table grows), collections in between
                        final String[][] seen = new String[4][2000];
                        Thread[] threads = new Thread[4];
                        for (int t = 0; t < threads.length; t++) {
                            final int me = t;
                            threads[t] = new Thread(new Runnable() {
                                public void run() {
                                    for (int i = 0; i < 20000; i++) {
                                        String s = built("key", String.valueOf(i)).intern();
                                        if (i % 10 == 0) seen[me][i / 10] = s;
                                    }
                                }
                            });
                            threads[t].start();
                        }
                        for (Thread t : threads) t.join();
                        System.gc();
                        boolean same = true;
                        for (int i = 0; i < 2000; i++) {
                            same &= seen[0][i] == seen[1][i] && seen[1][i] == seen[2][i] && seen[2][i] == seen[3][i];
                        }
                        System.out.println(same + " " + (built("key", "19990").intern() == seen[0][1999]));
                    }
                }
                """, StandardCharsets.UTF_8);

        final Path out = tempDir.resolve("out");
        Files.createDirectories(out);

        System.setProperty("nabu.runtime",
                new File(root, "runtime/nabu_runtime.c").toPath().toAbsolutePath().toString());
        final var options = new CompilerOptions.CompilerOptionsBuilder()
                .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, "true")
                .option(CompilerOption.SOURCE_PATH, srcDir.toString())
                .option(CompilerOption.CLASS_OUTPUT, out.toString())
                .option(CompilerOption.CLASS_PATH, libClasses.toString())
                .option(CompilerOption.BACKEND, "LLVM")
                .option(CompilerOption.GC, "BOEHM")
                .option(CompilerOption.SYSTEM, new File(root, "compiler/src/test/resources").getAbsolutePath())
                .build();
        final var diagnostics = new java.util.ArrayList<String>();
        final var compiler = new NabuCompiler();
        compiler.setListener(d -> diagnostics.add(d.getKind() + ": " + d.getMessage(java.util.Locale.getDefault())));
        assertEquals(0, compiler.compile(options), String.join("\n", diagnostics));
        final Path exe;
        try (Stream<Path> walk = Files.walk(out)) {
            exe = walk.filter(NativeToolchain::isExecutableOutput).findFirst().orElseThrow();
        }
        final String keep = System.getProperty("nabu.keepExe");
        if (keep != null) {
            Files.copy(exe, Path.of(keep), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try (Stream<Path> walk = Files.walk(out)) {
                final Path ll = walk.filter(p -> p.getFileName().toString().endsWith(".ll"))
                        .max(java.util.Comparator.comparingLong(p -> p.toFile().length())).orElse(null);
                if (ll != null) {
                    Files.copy(ll, Path.of(keep.substring(0, keep.length() - ".exe".length()) + ".ll"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        final Path log = tempDir.resolve("run.log");
        final Process proc = NativeToolchain.run(exe.toAbsolutePath()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!proc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new AssertionError("programma hangt; output tot nu toe:\n"
                    + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        }
        final String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).replace("\r\n", "\n");
        final int exit = proc.exitValue();
        assertEquals("""
                true true true true
                true true true
                true false
                true true
                """, output, "exit=" + exit);
        assertEquals(0, exit, output);
    }
}
