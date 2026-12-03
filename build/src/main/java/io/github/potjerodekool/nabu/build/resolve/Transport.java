package io.github.potjerodekool.nabu.build.resolve;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;

/** How a file is fetched from the URL of a repository. */
public interface Transport {

    /**
     * Writes what is at {@code uri} to {@code target}.
     *
     * @return false when it is not there (404, or no such file); an {@link IOException} for any other failure
     */
    boolean download(URI uri, Path target) throws IOException;

    /** {@code file:} and {@code http(s):}; a redirect is followed (never from https to http). */
    final class Default implements Transport {

        private final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        @Override
        public boolean download(final URI uri, final Path target) throws IOException {
            final String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                final Path source = Path.of(uri);
                if (!Files.isRegularFile(source)) {
                    return false;
                }
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                return true;
            }
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IOException("unsupported scheme in " + uri + " (file, http and https are)");
            }
            final HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(120))
                    .header("User-Agent", "nabu-build")
                    .GET()
                    .build();
            try {
                final HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    final int status = response.statusCode();
                    if (status == 404 || status == 410) {
                        return false;
                    }
                    if (status != 200) {
                        throw new IOException("HTTP " + status + " for " + uri);
                    }
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                    return true;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while fetching " + uri, e);
            }
        }
    }
}
