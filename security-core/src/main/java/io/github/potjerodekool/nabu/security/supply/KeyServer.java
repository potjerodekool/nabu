package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.osv.Fetcher;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Asks a keyserver (HKP, over https) for a key by its full fingerprint. The answer is not trusted: whoever calls this checks that the data holds a key with
 * that fingerprint. It is the only network use of the key command, and it happens only when the person runs {@code fetch} or {@code refresh}.
 */
public interface KeyServer {

    /** The most that a key may be: a key with many signatures is a few hundred kilobytes. */
    int MAX_BYTES = 1024 * 1024;

    String DEFAULT = "https://keyserver.ubuntu.com";

    /** The bytes at this address; an {@link IOException} for anything but a complete answer of at most {@link #MAX_BYTES}. */
    byte[] get(URI uri) throws IOException;

    /** The address that asks {@code server} for the key with this full fingerprint. */
    static URI lookup(final String server, final String fingerprint) {
        final var base = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
        final var uri = URI.create(base + "/pks/lookup?op=get&options=mr&search=0x" + fingerprint);
        if (!Fetcher.allowed(uri)) {
            throw new IllegalArgumentException("a keyserver must be an https address, not " + server);
        }
        return uri;
    }

    /** Over HTTP, for the keyserver and for any other file that Nabu fetches the same way; the errors say "the server" and the caller names the address. */
    static KeyServer http() {
        return uri -> {
            final var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(30)).build();
            try {
                final var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                try (var in = response.body()) {
                    if (response.statusCode() == 404) {
                        throw new IOException("the server has no such key or file");
                    }
                    if (response.statusCode() != 200) {
                        throw new IOException("the server answered HTTP " + response.statusCode()
                                + (response.statusCode() / 100 == 3 ? " (a redirect from https to http is not followed)" : ""));
                    }
                    final var data = in.readNBytes(MAX_BYTES + 1);
                    if (data.length > MAX_BYTES) {
                        throw new IOException("the answer is more than " + MAX_BYTES + " bytes");
                    }
                    return data;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            } catch (final javax.net.ssl.SSLException e) {
                // a server with a certificate of the organization itself: the JDK does not know it until it is told
                final var unknown = e.getMessage() != null && e.getMessage().contains("PKIX");
                throw new IOException(e.getMessage() + (unknown ? " (the JDK does not trust the certificate of " + uri.getHost()
                        + "; for a certificate authority of your own set -Djavax.net.ssl.trustStore in NABU_JAVA_OPTS)" : ""), e);
            } catch (final IOException e) {
                // a refused connection has no message at all
                if (e.getMessage() == null) {
                    throw new IOException("no connection to " + uri.getAuthority(), e);
                }
                throw e;
            }
        };
    }
}
