package io.github.potjerodekool.nabu.security.supply;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a person reads when a key or a list cannot be fetched (#289). Plain http on localhost; https was tried by hand. */
class KeyServerTest {

    @Test
    void theErrorSaysWhatTheServerDid() throws Exception {
        final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            final var status = exchange.getRequestURI().getPath().equals("/moved") ? 302 : 404;
            if (status == 302) {
                exchange.getResponseHeaders().add("Location", "ftp://example.test/elsewhere");
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        try {
            final var base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals("the server has no such key or file", message(base + "/none"));
            assertEquals("the server answered HTTP 302 (a redirect from https to http is not followed)", message(base + "/moved"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRefusedConnectionIsNotReportedAsNull() throws Exception {
        final int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        assertEquals("no connection to 127.0.0.1:" + port, message("http://127.0.0.1:" + port + "/x"));
    }

    private static String message(final String uri) {
        return assertThrows(IOException.class, () -> KeyServer.http().get(URI.create(uri))).getMessage();
    }
}
