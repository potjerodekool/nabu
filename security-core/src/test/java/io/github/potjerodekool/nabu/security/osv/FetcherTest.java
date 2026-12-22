package io.github.potjerodekool.nabu.security.osv;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FetcherTest {

    private static final byte[] CONTENT = new byte[100_000];

    static {
        for (int i = 0; i < CONTENT.length; i++) {
            CONTENT[i] = (byte) (i * 31);
        }
    }

    @TempDir
    Path dir;

    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile boolean cutShort;
    private volatile String lastRange;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/all.zip", exchange -> {
            requests.incrementAndGet();
            final var range = exchange.getRequestHeaders().getFirst("Range");
            lastRange = range;
            byte[] body = CONTENT;
            int status = 200;
            if (range != null && range.startsWith("bytes=")) {
                final int from = Integer.parseInt(range.substring(6, range.length() - 1));
                body = Arrays.copyOfRange(CONTENT, from, CONTENT.length);
                status = 206;
            }
            exchange.sendResponseHeaders(status, body.length);
            try (var out = exchange.getResponseBody()) {
                if (cutShort && status == 200) {
                    out.write(body, 0, 40_000);
                    out.flush();
                    exchange.close();
                    return;
                }
                out.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/all.zip");
    }

    private static String sha() throws Exception {
        final var digest = java.security.MessageDigest.getInstance("SHA-256").digest(CONTENT);
        return java.util.HexFormat.of().formatHex(digest);
    }

    @Test
    void onlyHttpsIsAllowedAndHttpOnlyToTheLoopback() {
        assertTrue(Fetcher.allowed(URI.create("https://osv-vulnerabilities.storage.googleapis.com/Maven/all.zip")));
        assertFalse(Fetcher.allowed(URI.create("http://osv-vulnerabilities.storage.googleapis.com/Maven/all.zip")));
        assertFalse(Fetcher.allowed(URI.create("ftp://example.org/all.zip")));
        assertFalse(Fetcher.allowed(URI.create("file:///etc/passwd")));
        assertFalse(Fetcher.allowed(URI.create("http://localhost.example.org/all.zip")));
        assertTrue(Fetcher.allowed(URI.create("http://localhost:8080/all.zip")));
        assertTrue(Fetcher.allowed(URI.create("http://127.0.0.1:8080/all.zip")));
        final var refused = assertThrows(IOException.class, () -> Fetcher.http().fetch(URI.create("http://example.org/all.zip"), dir.resolve("x.zip"), null));
        assertTrue(refused.getMessage().contains("only https"));
    }

    @Test
    void aDownloadGetsItsFinalNameAndItsChecksumIsChecked() throws Exception {
        final var target = dir.resolve("all.zip");
        assertEquals(sha(), Fetcher.http().fetch(uri(), target, sha()));
        assertArrayEquals(CONTENT, Files.readAllBytes(target));
        assertFalse(Files.exists(dir.resolve("all.zip.part")));
    }

    @Test
    void aWrongChecksumRemovesTheDownloadAndLeavesNoFinalFile() {
        final var target = dir.resolve("all.zip");
        final var failure = assertThrows(IOException.class, () -> Fetcher.http().fetch(uri(), target, "0".repeat(64)));
        assertTrue(failure.getMessage().contains("not the expected"));
        assertFalse(Files.exists(target));
        assertFalse(Files.exists(dir.resolve("all.zip.part")));
    }

    @Test
    void aCutDownloadKeepsThePartAndTheNextCallResumesFromIt() throws Exception {
        final var target = dir.resolve("all.zip");
        cutShort = true;
        final var failure = assertThrows(IOException.class, () -> Fetcher.http().fetch(uri(), target, sha()));
        assertTrue(failure.getMessage().contains("resume") || failure.getMessage().contains("incomplete") || failure.getMessage().contains("premature"),
                failure.getMessage());
        assertFalse(Files.exists(target));
        assertTrue(Files.size(dir.resolve("all.zip.part")) > 0);
        assertTrue(Files.size(dir.resolve("all.zip.part")) < CONTENT.length);
        cutShort = false;
        assertEquals(sha(), Fetcher.http().fetch(uri(), target, sha()));
        assertTrue(lastRange.startsWith("bytes="), lastRange);
        assertArrayEquals(CONTENT, Files.readAllBytes(target));
    }

    @Test
    void anErrorStatusIsAnError() {
        server.removeContext("/all.zip");
        final var failure = assertThrows(IOException.class, () -> Fetcher.http().fetch(uri(), dir.resolve("all.zip"), null));
        assertTrue(failure.getMessage().contains("404"));
    }
}
