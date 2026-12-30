package io.github.potjerodekool.nabu.build.resolve;

import io.github.potjerodekool.tools.model.Repository;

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
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** How a file is fetched from the URL of a repository. */
public interface Transport {

    /**
     * Writes what is at {@code uri} to {@code target}.
     *
     * @return false when it is not there (404, or no such file); an {@link IOException} for any other failure
     */
    boolean download(URI uri, Path target) throws IOException;

    /**
     * Writes what is at {@code uri}, a file of {@code repository}, to {@code target}: with the login of that repository when it has one.
     * A transport that knows no logins fetches it as {@link #download(URI, Path)} does.
     */
    default boolean download(final URI uri, final Path target, final Repository repository) throws IOException {
        return download(uri, target);
    }

    /**
     * {@code file:} and {@code http(s):}; a redirect is followed (never from https to http).
     * <p>
     * A repository with a login ({@link RepositoryCredentials}) gets an {@code Authorization} header, only over https (or http to this
     * machine), and only for the scheme, host and port of the repository itself: a redirect to another host (a CDN, a signed storage
     * URL) is followed without it, so the login never leaves the repository.
     */
    final class Default implements Transport {

        private static final int MAX_REDIRECTS = 5;

        private final HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        /** For a request with a login: the redirects are followed here, so the header goes to the repository only. */
        private final HttpClient noRedirects = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        private final RepositoryCredentials credentials;

        /** Without logins. */
        public Default() {
            this(RepositoryCredentials.none());
        }

        public Default(final RepositoryCredentials credentials) {
            this.credentials = Objects.requireNonNull(credentials);
        }

        @Override
        public boolean download(final URI uri, final Path target) throws IOException {
            final String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                return copyFile(uri, target);
            }
            checkHttp(uri);
            return receive(client, request(uri, null), uri, target, null);
        }

        @Override
        public boolean download(final URI uri, final Path target, final Repository repository) throws IOException {
            if ("file".equals(uri.getScheme())) {
                return copyFile(uri, target);
            }
            final Optional<RepositoryCredentials.Login> login;
            try {
                login = credentials.forRepository(repository.name());
            } catch (final ResolveException e) {
                throw new IOException(e.getMessage(), e);
            }
            if (login.isEmpty()) {
                checkHttp(uri);
                return receive(client, request(uri, null), uri, target, repository.name());
            }
            final URI base = URI.create(repository.url());
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !isLoopback(uri.getHost())) {
                throw new IOException("repository " + repository.name() + " has a login, which is only sent over https (" + uri + ")");
            }
            URI current = uri;
            for (int redirects = 0; ; redirects++) {
                checkHttp(current);
                final String authorization = sameOrigin(base, current) ? login.get().authorization() : null;
                final HttpResponse<InputStream> response = send(noRedirects, request(current, authorization), current);
                final int status = response.statusCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    response.body().close();
                    final String location = response.headers().firstValue("Location")
                            .orElseThrow(() -> new IOException("HTTP " + status + " without Location for " + uri));
                    final URI next = current.resolve(location);
                    if ("https".equalsIgnoreCase(current.getScheme()) && !"https".equalsIgnoreCase(next.getScheme())) {
                        throw new IOException(uri + " redirects from https to " + next.getScheme() + ": refused");
                    }
                    if (redirects >= MAX_REDIRECTS) {
                        throw new IOException("more than " + MAX_REDIRECTS + " redirects for " + uri);
                    }
                    current = next;
                    continue;
                }
                return store(response, uri, target, repository.name(), true);
            }
        }

        private static boolean copyFile(final URI uri, final Path target) throws IOException {
            final Path source = Path.of(uri);
            if (!Files.isRegularFile(source)) {
                return false;
            }
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            return true;
        }

        private static void checkHttp(final URI uri) throws IOException {
            final String scheme = uri.getScheme();
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IOException("unsupported scheme in " + uri + " (file, http and https are)");
            }
        }

        private static HttpRequest request(final URI uri, final String authorization) {
            final HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(120))
                    .header("User-Agent", "nabu-build")
                    .GET();
            if (authorization != null) {
                builder.header("Authorization", authorization);
            }
            return builder.build();
        }

        private boolean receive(final HttpClient httpClient, final HttpRequest request, final URI uri, final Path target, final String repository)
                throws IOException {
            return store(send(httpClient, request, uri), uri, target, repository, false);
        }

        private static HttpResponse<InputStream> send(final HttpClient httpClient, final HttpRequest request, final URI uri) throws IOException {
            try {
                return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while fetching " + uri, e);
            }
        }

        private static boolean store(final HttpResponse<InputStream> response, final URI uri, final Path target, final String repository,
                                     final boolean withLogin) throws IOException {
            try (InputStream in = response.body()) {
                final int status = response.statusCode();
                if (status == 404 || status == 410) {
                    return false;
                }
                if ((status == 401 || status == 403) && repository != null) {
                    throw new IOException("HTTP " + status + " for " + uri + ": " + (withLogin
                            ? "the repository " + repository + " refused the login"
                            : "the repository " + repository + " needs a login: " + RepositoryCredentials.hint(repository)));
                }
                if (status != 200) {
                    throw new IOException("HTTP " + status + " for " + uri);
                }
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                return true;
            }
        }

        private static boolean sameOrigin(final URI a, final URI b) {
            return a.getScheme() != null && a.getScheme().equalsIgnoreCase(b.getScheme())
                    && a.getHost() != null && a.getHost().toLowerCase(Locale.ROOT).equals(Objects.toString(b.getHost(), "").toLowerCase(Locale.ROOT))
                    && port(a) == port(b);
        }

        private static int port(final URI uri) {
            if (uri.getPort() != -1) {
                return uri.getPort();
            }
            return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }

        private static boolean isLoopback(final String host) {
            return host != null && (host.equals("localhost") || host.startsWith("127.") || host.equals("[::1]") || host.equals("::1"));
        }
    }
}
