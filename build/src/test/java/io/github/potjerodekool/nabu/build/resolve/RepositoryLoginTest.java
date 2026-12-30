package io.github.potjerodekool.nabu.build.resolve;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.potjerodekool.tools.model.Repository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The login of a repository, over HTTP on this machine. */
class RepositoryLoginTest {

    private static final MavenCoordinates ARTIFACT = MavenCoordinates.of("com.acme", "scanner", "3.1");
    private static final byte[] JAR = "a private jar".getBytes(StandardCharsets.UTF_8);
    private static final String BASIC = "Basic " + Base64.getEncoder().encodeToString("deploy:s3cret".getBytes(StandardCharsets.UTF_8));

    @TempDir
    Path dir;

    private final List<HttpServer> servers = new ArrayList<>();
    /** The Authorization header of every request, by path ("-" for none). */
    private final List<String> seen = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(server -> server.stop(0));
    }

    @Test
    void theLoginIsSentAndTheArtifactIsFetched() throws Exception {
        final var base = privateRepository(BASIC);
        final var fetcher = fetcher(Map.of("NABU_REPOSITORY_ACME_USERNAME", "deploy", "NABU_REPOSITORY_ACME_PASSWORD", "s3cret"));

        final var fetched = fetcher.fetch(ARTIFACT, List.of(new Repository("acme", base + "repo/")));

        assertArrayEquals(JAR, Files.readAllBytes(fetched.file()));
        assertEquals("acme", fetched.repository());
        assertTrue(seen.stream().allMatch(line -> line.endsWith(BASIC)), seen.toString());
    }

    @Test
    void aTokenIsSentAsBearer() throws Exception {
        final var base = privateRepository("Bearer t0ken");
        final var fetcher = fetcher(Map.of("NABU_REPOSITORY_ACME_TOKEN", "t0ken"));

        assertArrayEquals(JAR, Files.readAllBytes(fetcher.fetch(ARTIFACT, List.of(new Repository("acme", base + "repo/"))).file()));
    }

    @Test
    void withoutALoginTheErrorSaysWhereToPutIt() throws Exception {
        final var base = privateRepository(BASIC);
        final var fetcher = fetcher(Map.of());

        final var e = assertThrows(ResolveException.class, () -> fetcher.fetch(ARTIFACT, List.of(new Repository("acme", base + "repo/"))));

        assertTrue(e.getMessage().contains("HTTP 401") && e.getMessage().contains("needs a login")
                && e.getMessage().contains("NABU_REPOSITORY_ACME_TOKEN"), e.getMessage());
    }

    @Test
    void aWrongLoginIsReportedAsRefused() throws Exception {
        final var base = privateRepository(BASIC);
        final var fetcher = fetcher(Map.of("NABU_REPOSITORY_ACME_TOKEN", "wrong"));

        final var e = assertThrows(ResolveException.class, () -> fetcher.fetch(ARTIFACT, List.of(new Repository("acme", base + "repo/"))));

        assertTrue(e.getMessage().contains("refused the login"), e.getMessage());
        assertFalse(e.getMessage().contains("wrong"), "the token is not in the message");
    }

    @Test
    void theLoginIsOnlySentToTheRepositoryNotToTheHostItRedirectsTo() throws Exception {
        final var storage = serve(server -> server.createContext("/blob/", exchange -> {
            record(exchange);
            respond(exchange, 200, JAR);
        }));
        final var base = serve(server -> {
            server.createContext("/repo/", exchange -> {
                record(exchange);
                if (!BASIC.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, new byte[0]);
                    return;
                }
                final String path = exchange.getRequestURI().getPath();
                if (path.endsWith(".jar")) {
                    exchange.getResponseHeaders().add("Location", storage + "blob/scanner.jar");
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                } else if (path.endsWith(".jar.sha256")) {
                    respond(exchange, 200, sha256(JAR).getBytes(StandardCharsets.US_ASCII));
                } else {
                    respond(exchange, 404, new byte[0]);
                }
            });
        });
        final var transport = new Transport.Default(RepositoryCredentials.load(null,
                Map.of("NABU_REPOSITORY_ACME_USERNAME", "deploy", "NABU_REPOSITORY_ACME_PASSWORD", "s3cret")));
        final var target = dir.resolve("download.jar");

        assertTrue(transport.download(URI.create(base + "repo/" + ARTIFACT.path()), target, new Repository("acme", base + "repo/")));

        assertArrayEquals(JAR, Files.readAllBytes(target));
        assertTrue(seen.contains("/repo/" + ARTIFACT.path() + " " + BASIC), seen.toString());
        assertTrue(seen.contains("/blob/scanner.jar -"), "no login for the other host: " + seen);
    }

    @Test
    void aLoginIsNotSentOverPlainHttpToAnotherMachine() {
        final var transport = new Transport.Default(RepositoryCredentials.load(null, Map.of("NABU_REPOSITORY_ACME_TOKEN", "t")));

        final var e = assertThrows(IOException.class, () -> transport.download(URI.create("http://repo.example.invalid/x.jar"),
                dir.resolve("x.jar"), new Repository("acme", "http://repo.example.invalid/")));

        assertTrue(e.getMessage().contains("only sent over https"), e.getMessage());
    }

    @Test
    void aRepositoryWithoutLoginIsFetchedAsBefore() throws Exception {
        final var base = serve(server -> server.createContext("/repo/", exchange -> {
            record(exchange);
            final String path = exchange.getRequestURI().getPath();
            if (path.endsWith(".jar")) {
                respond(exchange, 200, JAR);
            } else if (path.endsWith(".jar.sha256")) {
                respond(exchange, 200, sha256(JAR).getBytes(StandardCharsets.US_ASCII));
            } else {
                respond(exchange, 404, new byte[0]);
            }
        }));
        final var fetcher = fetcher(Map.of("NABU_REPOSITORY_OTHER_TOKEN", "t"));

        fetcher.fetch(ARTIFACT, List.of(new Repository("central", base + "repo/")));

        assertTrue(seen.stream().allMatch(line -> line.endsWith(" -")), "the login of another repository is not sent: " + seen);
    }

    // A repository that wants the given Authorization header for every file

    private URI privateRepository(final String authorization) throws IOException {
        return serve(server -> server.createContext("/repo/", exchange -> {
            record(exchange);
            if (!authorization.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                respond(exchange, 401, new byte[0]);
                return;
            }
            final String path = exchange.getRequestURI().getPath();
            if (path.endsWith(".jar")) {
                respond(exchange, 200, JAR);
            } else if (path.endsWith(".jar.sha256")) {
                respond(exchange, 200, sha256(JAR).getBytes(StandardCharsets.US_ASCII));
            } else {
                respond(exchange, 404, new byte[0]);
            }
        }));
    }

    private ArtifactFetcher fetcher(final Map<String, String> environment) {
        return new ArtifactFetcher(dir.resolve("cache"), new Transport.Default(RepositoryCredentials.load(null, environment)),
                ArtifactFetcher.Options.defaults());
    }

    private URI serve(final java.util.function.Consumer<HttpServer> routes) throws IOException {
        final var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        routes.accept(server);
        server.start();
        servers.add(server);
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    private void record(final HttpExchange exchange) {
        final String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        seen.add(exchange.getRequestURI().getPath() + " " + (authorization != null ? authorization : "-"));
    }

    private static void respond(final HttpExchange exchange, final int status, final byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
