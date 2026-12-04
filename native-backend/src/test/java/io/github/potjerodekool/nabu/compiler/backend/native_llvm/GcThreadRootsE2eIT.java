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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The roots of all threads (docs/gc-generational-design.md, step 2): with the vendored collector the patched bdwgc tells the
 * runtime which stack and registers of every thread it scans, and the dry run of a nursery collection reads them
 * (NABU_NURSERY_VERIFY=1). A program with three threads that allocate must report at least four threads (the main thread too)
 * with a stack each, in a collection that happens while they run.
 */
class GcThreadRootsE2eIT {

    @TempDir
    Path tempDir;

    @Test
    void theDryRunSeesTheStacksOfAllThreads() throws Exception {
        NativeToolchain.assumeGcc();
        var root = new File(".").getAbsoluteFile();
        while (!root.isDirectory() || !"nabu".equals(root.getName())) root = root.getParentFile();

        final Path srcDir = tempDir.resolve("src");
        Files.createDirectories(srcDir.resolve("app"));
        Files.writeString(srcDir.resolve("app/Main.java"), """
                package app;

                import java.util.*;

                public class Main {
                    static final java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();

                    static long work(int seed) {
                        // all threads are running before any of them allocates: a slow machine cannot let one finish first
                        started.incrementAndGet();
                        while (started.get() < 3) {
                            Thread.yield();
                        }
                        long sum = 0;
                        for (int round = 0; round < 30; round++) {
                            Map<Integer, String> m = new HashMap<>();
                            for (int i = 0; i < 40000; i++) {
                                m.put(i, "v" + (i + seed + round));
                            }
                            for (String s : m.values()) {
                                sum += s.length();
                            }
                        }
                        return sum;
                    }

                    public static void main(String[] args) throws Exception {
                        final long[] results = new long[3];
                        final Thread[] threads = new Thread[3];
                        for (int t = 0; t < 3; t++) {
                            final int id = t;
                            threads[t] = new Thread(() -> { results[id] = work(id); });
                            threads[t].start();
                        }
                        long total = 0;
                        for (int t = 0; t < 3; t++) {
                            threads[t].join();
                            total += results[t];
                        }
                        System.out.println("total " + total);
                    }
                }
                """, StandardCharsets.UTF_8);

        final Path out = tempDir.resolve("out");
        Files.createDirectories(out);
        System.setProperty("nabu.runtime", new File(root, "runtime/nabu_runtime.c").toPath().toAbsolutePath().toString());
        System.setProperty("nabu.gc.vendored", "true");
        System.setProperty("nabu.gc.nursery", "true");
        try {
            final var options = new CompilerOptions.CompilerOptionsBuilder()
                    .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, "true")
                    .option(CompilerOption.SOURCE_PATH, srcDir.toString())
                    .option(CompilerOption.CLASS_OUTPUT, out.toString())
                    .option(CompilerOption.BACKEND, "LLVM")
                    .option(CompilerOption.GC, "BOEHM")
                    .option(CompilerOption.SYSTEM, new File(root, "compiler/src/test/resources").getAbsolutePath())
                    .build();
            final var diagnostics = new java.util.ArrayList<String>();
            final var compiler = new NabuCompiler();
            compiler.setListener(d -> diagnostics.add(d.getKind() + ": " + d.getMessage(java.util.Locale.getDefault())));
            assertEquals(0, compiler.compile(options), String.join("\n", diagnostics));
        } finally {
            System.clearProperty("nabu.gc.vendored");
            System.clearProperty("nabu.gc.nursery");
        }
        final Path exe;
        try (Stream<Path> walk = Files.walk(out)) {
            exe = walk.filter(NativeToolchain::isExecutableOutput).findFirst().orElseThrow();
        }
        final Path log = tempDir.resolve("run.log");
        final ProcessBuilder builder = NativeToolchain.run(exe.toAbsolutePath()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("NABU_NURSERY_VERIFY", "1");
        final Process proc = builder.start();
        if (!proc.waitFor(600, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new AssertionError("the program hangs; output so far:\n" + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        }
        final String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(0, proc.exitValue(), output);
        // the sum of the three threads (checked with a plain JVM): a run in which the collector lost objects gives another number
        assertTrue(output.contains("total 20605049"), output);
        final var matcher = java.util.regex.Pattern.compile("thread roots: (\\d+) threads, (\\d+) KB of stack").matcher(output);
        int most = 0;
        boolean any = false;
        while (matcher.find()) {
            any = true;
            most = Math.max(most, Integer.parseInt(matcher.group(1)));
        }
        assertTrue(any, "no 'thread roots' line in:\n" + output);
        assertTrue(output.contains(" pins: "), "no pins line in:\n" + output);
        assertTrue(most >= 4, "the most threads in one collection: " + most + "\n" + output);

        // the same program with the collecting nursery (it frees what was not reached, nothing moves), with the space of a
        // collection poisoned until it is handed out again: the same answer, and at least one collection that did not fail
        final String expected = output.lines().filter(line -> line.startsWith("total ")).findFirst().orElseThrow();
        final Path log2 = tempDir.resolve("run2.log");
        final ProcessBuilder second = NativeToolchain.run(exe.toAbsolutePath()).redirectErrorStream(true).redirectOutput(log2.toFile());
        second.environment().put("NABU_NURSERY_COLLECT", "1");
        second.environment().put("NABU_NURSERY_STATS", "1");
        second.environment().put("NABU_NURSERY_POISON", "1");
        second.environment().put("NABU_NURSERY_MB", "32");
        final Process proc2 = second.start();
        if (!proc2.waitFor(600, java.util.concurrent.TimeUnit.SECONDS)) {
            proc2.destroyForcibly();
            throw new AssertionError("the program with collections hangs; output so far:\n" + new String(Files.readAllBytes(log2), StandardCharsets.UTF_8));
        }
        final String output2 = new String(Files.readAllBytes(log2), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(0, proc2.exitValue(), output2);
        assertTrue(output2.contains(expected), "expected '" + expected + "' in:\n" + output2);
        assertTrue(output2.contains("collection #1: done"), "no collection in:\n" + output2);
        assertFalse(output2.contains(": failed,"), output2);
    }
}
