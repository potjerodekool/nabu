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
import java.time.Duration;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A boolean argument of compiled code sets only the low byte of its register, and the runtime in C reads an int:
 * {@code Unsafe.park(false, nanos)} took {@code false} for {@code true} and returned at once, so a timed wait with a
 * blocker (a {@code Condition}, every delayed task queue) kept a processor busy.
 */
class BooleanArgumentE2eIT {

    private static final String EXPECTED = String.join("\n",
            "waited: true",
            "daemon: false",
            "");

    @TempDir
    Path tempDir;

    @Test
    void timedParkWithABlockerWaits() throws Exception {
        NativeToolchain.assumeGcc();
        var root = new File(".").getAbsoluteFile();
        while (!root.isDirectory() || !"nabu".equals(root.getName())) root = root.getParentFile();

        final Path libClasses = tempDir.resolve("libclasses");
        Files.createDirectories(libClasses);

        final Path srcDir = tempDir.resolve("src");
        Files.createDirectories(srcDir.resolve("app"));
        Files.writeString(srcDir.resolve("app/Main.java"), """
                package app;

                import java.util.concurrent.locks.*;

                public class Main {
                    public static void main(String[] args) throws Exception {
                        ReentrantLock lock = new ReentrantLock();
                        Condition never = lock.newCondition();
                        lock.lock();
                        long start = System.nanoTime();
                        never.awaitNanos(3_000_000_000L);
                        System.out.println("waited: " + (System.nanoTime() - start >= 2_900_000_000L));

                        Thread thread = new Thread(() -> {});
                        thread.setDaemon(false);
                        System.out.println("daemon: " + thread.isDaemon());
                    }
                }
                """, StandardCharsets.UTF_8);

        final Path out = tempDir.resolve("out");
        final Path config = out.resolve("META-INF/native-image/test");
        Files.createDirectories(config);
        Files.writeString(config.resolve("reflect-config.json"), """
                [ ]
                """);

        System.setProperty("nabu.runtime",
                new File(root, "runtime/nabu_runtime.c").toPath().toAbsolutePath().toString());
        final var options = new CompilerOptions.CompilerOptionsBuilder()
                .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, "true")
                .option(CompilerOption.SOURCE_PATH, srcDir.toString())
                .option(CompilerOption.CLASS_OUTPUT, out.toString())
                .option(CompilerOption.CLASS_PATH, libClasses.toString())
                .option(CompilerOption.BACKEND, "LLVM")
                .option(CompilerOption.GC, "BOEHM")
                // without optimization the caller copies only the low byte of the register
                .option(CompilerOption.OPT, "NONE")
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
        // the processor time of the program, looked at while it runs: an ended process does not tell it any more
        Duration cpu = Duration.ZERO;
        final long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!proc.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            cpu = proc.info().totalCpuDuration().orElse(cpu);
            if (System.nanoTime() > deadline) {
                proc.destroyForcibly();
                throw new AssertionError("programma hangt; output tot nu toe:\n"
                        + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
            }
        }
        final String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).replace("\r\n", "\n");
        final int exit = proc.exitValue();
        assertEquals(EXPECTED, output, "exit=" + exit);
        assertEquals(0, exit, output);
        assertTrue(cpu.compareTo(Duration.ofMillis(1500)) < 0, "a thread that waits 3 s used " + cpu + " of processor time");
    }
}
