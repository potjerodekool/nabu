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
 * {@code Method.getDefaultValue} of the elements of an annotation type from a library (bytecode), asked by library
 * code (Spring's AnnotationTypeMapping checks that aliased attributes declare default values).
 */
class SocketChannelE2eIT {

    @TempDir
    Path tempDir;

    @Test
    void serverClientAndSelector() throws Exception {
        assertEquals("1 true 5 hello\nbye\n", build(SERVER_CLIENT_AND_SELECTOR));
    }

    /**
     * A wakeup of a selector is read when the selector returns. When it was not (IOUtil.drain used recv, which fails on
     * the eventfd of Linux and the pipe of macOS), the selector reports the wakeup again at once and a poller thread
     * spins at 100% of a core while the server is idle.
     */
    @Test
    void aWakeupOfTheSelectorIsReadOnce() throws Exception {
        assertEquals("1 true true\n", build("""
                package app;

                import java.nio.channels.*;

                public class Main {
                    public static void main(String[] args) throws Exception {
                        Selector selector = Selector.open();
                        selector.wakeup();
                        long t0 = System.nanoTime();
                        selector.select(5000);
                        boolean woken = System.nanoTime() - t0 < 2_000_000_000L;
                        long t1 = System.nanoTime();
                        selector.select(300);
                        boolean waited = System.nanoTime() - t1 >= 250_000_000L;
                        selector.close();
                        System.out.println("1 " + woken + " " + waited);
                    }
                }
                """));
    }

    private String build(final String mainSource) throws Exception {
        NativeToolchain.assumeGcc();
        var root = new File(".").getAbsoluteFile();
        while (!root.isDirectory() || !"nabu".equals(root.getName())) root = root.getParentFile();

        final Path libClasses = tempDir.resolve("libclasses");
        Files.createDirectories(libClasses);

        final Path srcDir = tempDir.resolve("src");
        Files.createDirectories(srcDir.resolve("app"));
        Files.writeString(srcDir.resolve("app/Main.java"), mainSource, StandardCharsets.UTF_8);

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
        if (!proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new AssertionError("programma hangt; output tot nu toe:\n"
                    + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        }
        final String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).replace("\r\n", "\n");
        final int exit = proc.exitValue();
        assertEquals(0, exit, output);
        return output;
    }

    private static final String SERVER_CLIENT_AND_SELECTOR = """
                package app;

                import java.net.*;
                import java.nio.ByteBuffer;
                import java.nio.channels.*;

                public class Main {
                    public static void main(String[] args) throws Exception {
                        ServerSocketChannel server = ServerSocketChannel.open();
                        server.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0));
                        int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
                        Selector selector = Selector.open();
                        server.configureBlocking(false);
                        server.register(selector, SelectionKey.OP_ACCEPT);
                        SocketChannel client = SocketChannel.open(new InetSocketAddress("127.0.0.1", port));
                        client.setOption(StandardSocketOptions.TCP_NODELAY, true);
                        boolean nodelay = client.getOption(StandardSocketOptions.TCP_NODELAY);
                        int selected = selector.select(5000);
                        SocketChannel peer = server.accept();
                        client.write(ByteBuffer.wrap("hello".getBytes()));
                        peer.configureBlocking(true);
                        ByteBuffer buffer = ByteBuffer.allocate(16);
                        int read = peer.read(buffer);
                        System.out.println(selected + " " + (port > 0 && nodelay) + " " + read + " "
                                + new String(buffer.array(), 0, buffer.position()));
                        peer.write(ByteBuffer.wrap("bye".getBytes()));
                        ByteBuffer back = ByteBuffer.allocate(8);
                        client.read(back);
                        System.out.println(new String(back.array(), 0, back.position()));
                        client.close();
                        peer.close();
                        server.close();
                        selector.close();
                    }
                }
                """;
}

