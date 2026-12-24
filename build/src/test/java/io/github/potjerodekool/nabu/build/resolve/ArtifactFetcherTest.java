package io.github.potjerodekool.nabu.build.resolve;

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
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactFetcherTest {

    private static final MavenCoordinates GUAVA = MavenCoordinates.of("com.google.guava", "guava", "32.1.3-jre");
    private static final byte[] JAR = "not really a jar".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    // A repository on disk: the files and, when asked, their checksums

    private Path repo(final String name) throws IOException {
        return Files.createDirectories(dir.resolve(name));
    }

    private static Repository repository(final String name, final Path root) {
        return new Repository(name, root.toUri().toString());
    }

    private static String digest(final String algorithm, final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes));
    }

    private static void publish(final Path root, final String path, final byte[] content, final boolean sha256, final boolean sha1)
            throws Exception {
        final Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, content);
        if (sha256) {
            Files.writeString(root.resolve(path + ".sha256"), digest("SHA-256", content));
        }
        if (sha1) {
            Files.writeString(root.resolve(path + ".sha1"), digest("SHA-1", content) + "  " + file.getFileName() + "\n");
        }
    }

    private ArtifactFetcher fetcher(final boolean offline, final boolean allowMissing) {
        return new ArtifactFetcher(dir.resolve("cache"), new Transport.Default(), new ArtifactFetcher.Options(offline, allowMissing));
    }

    // Coordinates

    @Test
    void coordinatesGiveTheMavenPath() {
        assertEquals("com/google/guava/guava/32.1.3-jre/guava-32.1.3-jre.jar", GUAVA.path());
        assertEquals("com/google/guava/guava/32.1.3-jre/guava-32.1.3-jre.pom", GUAVA.pom().path());
        assertEquals("a/b/c/1.0/c-1.0-sources.jar", new MavenCoordinates("a.b", "c", "1.0", "sources", null).path());
        assertEquals("com.google.guava:guava:32.1.3-jre", GUAVA.toString());
    }

    @Test
    void coordinatesCannotLeaveTheRepository() {
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("..", "a", "1"));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a..b", "a", "1"));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a", "../../etc", "1"));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a", "b", "1/../2"));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a", "b", "1\\2"));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a", "b", ""));
        assertThrows(ResolveException.class, () -> MavenCoordinates.of("a", "b:c", "1"));
    }

    // Artifacts from a repository on disk

    @Test
    void fetchesStoresAndFindsItAgain() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);

        final var first = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertEquals("central", first.repository());
        assertEquals(digest("SHA-256", JAR), first.sha256());
        assertArrayEquals(JAR, Files.readAllBytes(first.file()));
        assertEquals(dir.resolve("cache").toAbsolutePath().resolve(GUAVA.path()), first.file());

        // the second time the repository is not needed: it is in the cache
        Files.delete(root.resolve(GUAVA.path()));
        final var second = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertEquals("cache", second.repository());
        assertEquals(first.sha256(), second.sha256());
    }

    private static final String SIGNATURE = "-----BEGIN PGP SIGNATURE-----\n\niQEzBAABCAAdFiEE\n=abcd\n-----END PGP SIGNATURE-----\n";

    @Test
    void theSignatureOfTheRepositoryIsKeptNextToTheFileAndNotVerified() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        Files.writeString(root.resolve(GUAVA.path() + ".asc"), SIGNATURE);

        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        final Path asc = fetched.file().resolveSibling(fetched.file().getFileName() + ".asc");
        assertEquals(SIGNATURE, Files.readString(asc));
        assertFalse(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc.none")));
        assertEquals(digest("SHA-256", JAR), fetched.sha256());
    }

    @Test
    void aSignatureWithTheMessageArmorOfPicocliIsAlsoKept() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        final String message = "-----BEGIN PGP MESSAGE-----\r\nVersion: BCPG v1.80\r\n\r\niQEzBAABCAAdFiEE\r\n-----END PGP MESSAGE-----\r\n";
        Files.writeString(root.resolve(GUAVA.path() + ".asc"), message);
        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertEquals(message, Files.readString(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc")));
        assertFalse(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc.none")));
    }

    @Test
    void noSignatureIsRecordedAsNone() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);

        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertFalse(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc")));
        assertTrue(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc.none")));
    }

    @Test
    void aFileThatIsNoSignatureAndOneThatIsTooBigCountAsNone() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        Files.writeString(root.resolve(GUAVA.path() + ".asc"), "<html>not found</html>");
        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        final Path asc = fetched.file().resolveSibling(fetched.file().getFileName() + ".asc");
        assertFalse(Files.exists(asc));
        assertTrue(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc.none")));

        final var other = MavenCoordinates.of("org.example", "big", "1.0");
        publish(root, other.path(), JAR, true, false);
        Files.writeString(root.resolve(other.path() + ".asc"), SIGNATURE + "x".repeat((int) ArtifactFetcher.MAX_SIGNATURE_BYTES));
        final var big = fetcher(false, false).fetch(other, List.of(repository("central", root)));
        assertFalse(Files.exists(big.file().resolveSibling(big.file().getFileName() + ".asc")));
        assertTrue(Files.exists(big.file().resolveSibling(big.file().getFileName() + ".asc.none")));
    }

    @Test
    void aSignatureThatCannotBeHadNeverFailsTheDownload() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        final var failing = new Transport() {
            @Override
            public boolean download(final URI uri, final Path target) throws IOException {
                if (uri.getPath().endsWith(".asc")) {
                    throw new IOException("connection reset");
                }
                return new Transport.Default().download(uri, target);
            }
        };
        final var fetched = new ArtifactFetcher(dir.resolve("cache"), failing, ArtifactFetcher.Options.defaults())
                .fetch(GUAVA, List.of(repository("central", root)));
        assertEquals(digest("SHA-256", JAR), fetched.sha256());
        assertFalse(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc")));
        assertFalse(Files.exists(fetched.file().resolveSibling(fetched.file().getFileName() + ".asc.none")), "not looked at, so no claim");
    }

    @Test
    void offlineDoesNotLookForASignature() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        Files.writeString(root.resolve(GUAVA.path() + ".asc"), SIGNATURE);
        final var cached = dir.resolve("cache").resolve(GUAVA.path());
        Files.createDirectories(cached.getParent());
        Files.write(cached, JAR);

        fetcher(true, false).fetch(GUAVA, List.of());
        assertFalse(Files.exists(cached.resolveSibling(cached.getFileName() + ".asc")));
        assertFalse(Files.exists(cached.resolveSibling(cached.getFileName() + ".asc.none")));
    }

    @Test
    void offlineUsesTheCacheOnly() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);

        final var e = assertThrows(ResolveException.class, () -> fetcher(true, false).fetch(GUAVA, List.of(repository("central", root))));
        assertTrue(e.getMessage().contains("offline"), e.getMessage());
        assertTrue(e.getMessage().contains("com.google.guava:guava:32.1.3-jre"), e.getMessage());

        fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertEquals("cache", fetcher(true, false).fetch(GUAVA, List.of()).repository());
    }

    @Test
    void aSha1ChecksumIsEnoughAndTheSha256IsWorkedOut() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, false, true);
        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("central", root)));
        assertEquals(digest("SHA-256", JAR), fetched.sha256());
    }

    @Test
    void aWrongChecksumStopsEverythingAndStoresNothing() throws Exception {
        final Path bad = repo("bad");
        final Path good = repo("good");
        publish(bad, GUAVA.path(), JAR, true, false);
        Files.writeString(bad.resolve(GUAVA.path() + ".sha256"), "0".repeat(64));
        publish(good, GUAVA.path(), JAR, true, false);

        final var f = fetcher(false, false);
        final var e = assertThrows(ResolveException.class, () -> f.fetch(GUAVA, List.of(repository("bad", bad), repository("good", good))));
        assertTrue(e.getMessage().contains("does not match"), e.getMessage());
        assertTrue(e.getMessage().contains("Nothing was stored"), e.getMessage());
        assertFalse(Files.exists(dir.resolve("cache").resolve(GUAVA.path())));
        try (var files = Files.list(dir.resolve("cache").resolve(GUAVA.directory()))) {
            assertEquals(0, files.count(), "no half-written file is left");
        }
    }

    @Test
    void aMissingChecksumIsAnErrorUnlessAllowed() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, false, false);
        final var repositories = List.of(repository("central", root));

        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false).fetch(GUAVA, repositories));
        assertTrue(e.getMessage().contains("no .sha256 or .sha1"), e.getMessage());
        assertFalse(Files.exists(dir.resolve("cache").resolve(GUAVA.path())));

        assertEquals(digest("SHA-256", JAR), fetcher(false, true).fetch(GUAVA, repositories).sha256());
    }

    @Test
    void theNextRepositoryIsTriedWhenTheFileIsNotThere() throws Exception {
        final Path first = repo("first");
        final Path second = repo("second");
        publish(second, GUAVA.path(), JAR, true, false);
        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(repository("first", first), repository("second", second)));
        assertEquals("second", fetched.repository());
    }

    @Test
    void notFoundAnywhereNamesEveryRepository() throws Exception {
        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false)
                .fetch(GUAVA, List.of(repository("first", repo("first")), repository("second", repo("second")))));
        assertTrue(e.getMessage().contains("first: not found"), e.getMessage());
        assertTrue(e.getMessage().contains("second: not found"), e.getMessage());
        assertThrows(ResolveException.class, () -> fetcher(false, false).fetch(GUAVA, List.of()));
    }

    @Test
    void aChecksumFileThatIsNoChecksumIsAnError() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, false, false);
        Files.writeString(root.resolve(GUAVA.path() + ".sha256"), "<html>an error page</html>");
        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false).fetch(GUAVA, List.of(repository("central", root))));
        assertTrue(e.getMessage().contains("does not hold a checksum"), e.getMessage());
    }

    @Test
    void aSidecarIsWrittenWhenTheCacheHadNone() throws Exception {
        final Path cached = dir.resolve("cache").toAbsolutePath().resolve(GUAVA.path());
        Files.createDirectories(cached.getParent());
        Files.write(cached, JAR);
        final var fetched = fetcher(true, false).fetch(GUAVA, List.of());
        assertEquals(digest("SHA-256", JAR), fetched.sha256());
        assertTrue(Files.exists(cached.resolveSibling(cached.getFileName() + ".sha256")));
    }

    // Over HTTP, on this machine

    private URI serve(final java.util.function.Consumer<HttpServer> routes) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        routes.accept(server);
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    private static void answer(final HttpServer server, final String path, final int status, final byte[] body) {
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    @Test
    void overHttpWithARedirectAndANotFound() throws Exception {
        final var requests = new AtomicInteger();
        final var base = serve(s -> {
            s.createContext("/repo/" + GUAVA.path(), exchange -> {
                if (!exchange.getRequestURI().getPath().endsWith(".asc")) {   // the look for a signature is not what is counted
                    requests.incrementAndGet();
                }
                exchange.getResponseHeaders().add("Location", "/mirror/" + GUAVA.path());
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            answer(s, "/mirror/" + GUAVA.path(), 200, JAR);
            try {
                answer(s, "/repo/" + GUAVA.path() + ".sha256", 200, digest("SHA-256", JAR).getBytes(StandardCharsets.US_ASCII));
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        });
        final var fetched = fetcher(false, false).fetch(GUAVA, List.of(new Repository("local", base + "repo")));
        assertArrayEquals(JAR, Files.readAllBytes(fetched.file()));
        assertEquals(1, requests.get());

        final var other = MavenCoordinates.of("x", "y", "1");
        assertThrows(ResolveException.class, () -> fetcher(false, false).fetch(other, List.of(new Repository("local", base + "repo"))));
    }

    @Test
    void aServerErrorIsNamedAndTheNextRepositoryIsTried() throws Exception {
        final Path good = repo("good");
        publish(good, GUAVA.path(), JAR, true, false);
        final var base = serve(s -> answer(s, "/", 500, "boom".getBytes(StandardCharsets.UTF_8)));
        final var fetched = fetcher(false, false).fetch(GUAVA,
                List.of(new Repository("broken", base.toString()), repository("good", good)));
        assertEquals("good", fetched.repository());

        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false)
                .fetch(MavenCoordinates.of("x", "y", "1"), List.of(new Repository("broken", base.toString()))));
        assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());
    }

    @Test
    void plainHttpIsRefusedExceptOnThisMachine() {
        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false)
                .fetch(GUAVA, List.of(new Repository("nexus", "http://nexus.example.com/repository/maven-public"))));
        assertTrue(e.getMessage().contains("use https"), e.getMessage());
    }

    // The versions of an artifact

    private static String metadata(final String... versions) {
        final var sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><metadata><groupId>g</groupId><artifactId>a</artifactId>"
                + "<versioning><latest>1</latest><versions>");
        for (final String v : versions) {
            sb.append("<version>").append(v).append("</version>");
        }
        return sb.append("</versions></versioning></metadata>").toString();
    }

    private static List<String> names(final List<Version> versions) {
        return versions.stream().map(Version::toString).toList();
    }

    @Test
    void listsTheVersionsOfAllRepositoriesSorted() throws Exception {
        final Path one = repo("one");
        final Path two = repo("two");
        publish(one, "g/a/maven-metadata.xml", metadata("1.10", "1.2", "2.0-rc1").getBytes(StandardCharsets.UTF_8), false, false);
        publish(two, "g/a/maven-metadata.xml", metadata("1.2", "1.9").getBytes(StandardCharsets.UTF_8), false, false);
        final var versions = fetcher(false, false).versions("g", "a", List.of(repository("one", one), repository("two", two)));
        assertEquals(List.of("1.2", "1.9", "1.10", "2.0-rc1"), names(versions));
    }

    @Test
    void theListIsKeptForOfflineUseAndWhenTheRepositoryIsDown() throws Exception {
        final Path one = repo("one");
        publish(one, "g/a/maven-metadata.xml", metadata("1.0", "1.1").getBytes(StandardCharsets.UTF_8), false, false);
        final var repositories = List.of(repository("one", one));
        fetcher(false, false).versions("g", "a", repositories);

        Files.delete(one.resolve("g/a/maven-metadata.xml"));
        assertEquals(List.of("1.0", "1.1"), names(fetcher(true, false).versions("g", "a", repositories)));
        assertEquals(List.of("1.0", "1.1"), names(fetcher(false, false).versions("g", "a", repositories))); // gone from the repository: the copy stays
    }

    @Test
    void noListAnywhereIsAnError() throws Exception {
        final var e = assertThrows(ResolveException.class, () -> fetcher(false, false)
                .versions("g", "a", List.of(repository("one", repo("one")))));
        assertTrue(e.getMessage().contains("no versions of g:a"), e.getMessage());
        assertThrows(ResolveException.class, () -> fetcher(true, false).versions("g", "a", List.of(repository("one", repo("one")))));
    }

    @Test
    void metadataThatIsNotMetadataDoesNotReplaceTheCopy() throws Exception {
        final Path one = repo("one");
        publish(one, "g/a/maven-metadata.xml", metadata("1.0").getBytes(StandardCharsets.UTF_8), false, false);
        final var repositories = List.of(repository("one", one));
        fetcher(false, false).versions("g", "a", repositories);

        Files.writeString(one.resolve("g/a/maven-metadata.xml"), "<html><body>login</body></html");
        assertEquals(List.of("1.0"), names(fetcher(false, false).versions("g", "a", repositories)));
    }

    @Test
    void aDoctypeInMetadataIsRefused() throws Exception {
        final Path one = repo("one");
        publish(one, "g/a/maven-metadata.xml", ("<?xml version=\"1.0\"?><!DOCTYPE metadata [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<metadata><versioning><versions><version>&x;</version></versions></versioning></metadata>").getBytes(StandardCharsets.UTF_8),
                false, false);
        assertThrows(ResolveException.class, () -> fetcher(false, false).versions("g", "a", List.of(repository("one", one))));
    }

    @Test
    void aVersionThatIsNotOneIsSkipped() throws Exception {
        final Path one = repo("one");
        publish(one, "g/a/maven-metadata.xml", metadata("1.0", "~weird", "2.0").getBytes(StandardCharsets.UTF_8), false, false);
        assertEquals(List.of("1.0", "2.0"), names(fetcher(false, false).versions("g", "a", List.of(repository("one", one)))));
    }

    @Test
    void threadsThatWantTheSameArtifactDownloadItOnce() throws Exception {
        final Path root = repo("central");
        publish(root, GUAVA.path(), JAR, true, false);
        final AtomicInteger downloads = new AtomicInteger();
        final Transport counting = (uri, target) -> {
            if (uri.getPath().endsWith(".jar")) {
                downloads.incrementAndGet();
                try {
                    Thread.sleep(100); // long enough for the other threads to arrive
                } catch (final InterruptedException e) {
                    throw new IOException(e);
                }
            }
            return new Transport.Default().download(uri, target);
        };
        final ArtifactFetcher fetcher = new ArtifactFetcher(dir.resolve("cache"), counting, ArtifactFetcher.Options.defaults());
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(10)) {
            final var results = new java.util.ArrayList<java.util.concurrent.Future<ArtifactFetcher.Fetched>>();
            for (int i = 0; i < 10; i++) {
                results.add(executor.submit(() -> fetcher.fetch(GUAVA, List.of(repository("central", root)))));
            }
            for (final var f : results) {
                assertEquals(digest("SHA-256", JAR), f.get().sha256());
            }
        }
        assertEquals(1, downloads.get());
    }
}
