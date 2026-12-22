package io.github.potjerodekool.nabu.security.osv;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

/**
 * Downloads one file. Only {@code https} is accepted ({@code http} only to the loopback address, for tests of the downloader itself).
 * The download goes to {@code <target>.part} and is resumed from there with a {@code Range} request if the server allows it; the size
 * is checked against {@code Content-Length}, the SHA-256 is computed and checked against the expected one if there is one, and only a
 * complete, checked file gets its final name.
 */
public interface Fetcher {

    /** @return the SHA-256 of the file that is now at {@code target} */
    String fetch(URI uri, Path target, String expectedSha256) throws IOException;

    /** The downloader that uses the network. */
    static Fetcher http() {
        return (uri, target, expectedSha256) -> HttpFetcher.fetch(uri, target, expectedSha256);
    }

    /** True for a URI that may be fetched: https, or http to localhost / 127.0.0.1 / ::1. */
    static boolean allowed(final URI uri) {
        final var scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return uri.getHost() != null;
        }
        if ("http".equalsIgnoreCase(scheme) && uri.getHost() != null) {
            final var host = uri.getHost();
            return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1");
        }
        return false;
    }

    final class HttpFetcher {

        private HttpFetcher() {
        }

        static String fetch(final URI uri, final Path target, final String expectedSha256) throws IOException {
            if (!allowed(uri)) {
                throw new IOException("only https can be used to download vulnerability data, not " + uri);
            }
            final var part = target.resolveSibling(target.getFileName() + ".part");
            Files.createDirectories(part.toAbsolutePath().getParent());
            final var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build();
            try {
                long have = Files.exists(part) ? Files.size(part) : 0;
                var response = send(client, uri, have);
                if (response.statusCode() == 416) {
                    // what is there is longer than or as long as the file at the server: start again
                    response.body().close();
                    Files.deleteIfExists(part);
                    have = 0;
                    response = send(client, uri, 0);
                }
                final int status = response.statusCode();
                if (status != 200 && status != 206) {
                    response.body().close();
                    throw new IOException("download of " + uri + " failed: HTTP " + status);
                }
                if (status == 200) {
                    have = 0;
                }
                final long expectedLength = response.headers().firstValueAsLong("Content-Length").orElse(-1) + (status == 206 ? have : 0);
                try (InputStream in = response.body();
                     OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE, status == 206 ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE)) {
                    in.transferTo(out);
                } catch (final IOException e) {
                    // the connection broke: keep what came, the next call resumes from it
                    throw new IOException("download of " + uri + " was cut off after " + Files.size(part) + " bytes (" + e.getMessage()
                            + "); run it again to resume", e);
                }
                if (expectedLength >= 0 && Files.size(part) != expectedLength) {
                    // keep the part: the next call resumes from it
                    throw new IOException("download of " + uri + " is incomplete: " + Files.size(part) + " of " + expectedLength
                            + " bytes (run it again to resume)");
                }
                final var sha = sha256(part);
                if (expectedSha256 != null && !expectedSha256.isEmpty() && !expectedSha256.equalsIgnoreCase(sha)) {
                    Files.deleteIfExists(part);
                    throw new IOException("the download of " + uri + " has SHA-256 " + sha + ", not the expected " + expectedSha256 + "; it was removed");
                }
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
                return sha;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("download of " + uri + " was interrupted");
            }
        }

        private static HttpResponse<InputStream> send(final HttpClient client, final URI uri, final long from) throws IOException, InterruptedException {
            final var builder = HttpRequest.newBuilder(uri).GET().header("User-Agent", "nabu-security");
            if (from > 0) {
                builder.header("Range", "bytes=" + from + "-");
            }
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        }

        static String sha256(final Path file) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                final var digest = MessageDigest.getInstance("SHA-256");
                final var buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, n);
                }
                return HexFormat.of().formatHex(digest.digest());
            } catch (final NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
