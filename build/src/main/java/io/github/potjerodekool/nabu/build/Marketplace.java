package io.github.potjerodekool.nabu.build;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.InMemoryFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.osv.JsonReader;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The marketplace: a register that says where a plugin is and which key signs it. It hosts no plugins, and it is not trusted for more than
 * the first use: what it says is written to {@code nabu.lock}, and a later answer with another key is refused.
 * <p>
 * Its address is {@code NABU_MARKETPLACE_URL}, or {@code url} in {@code [marketplace]} of {@code ~/.nabu/settings.toml}.
 */
final class Marketplace {

    static final String ENVIRONMENT = "NABU_MARKETPLACE_URL";

    /** A version that passed the check of the marketplace. */
    record Release(String version, String artifactUrl, String sha256) {
    }

    /**
     * @param releases the versions that passed, newest first
     */
    record Plugin(String id, String kind, String name, String description, String source, String repositoryUrl, String coordinates,
                  String githubRepository, String keyFingerprint, String publicKey, List<Release> releases) {

        /** The key as {@code nabu.lock} writes it: the fingerprint of PGP, or the whole key of Nabu. */
        String lockKey() {
            return source.equals("maven") ? keyFingerprint : publicKey;
        }
    }

    record Hit(String id, String kind, String name, String description) {
    }

    private final String url;
    private final Transport transport;

    Marketplace(final String url, final Transport transport) {
        this.url = url;
        this.transport = transport;
    }

    /** The marketplace of the user; its methods fail when no address is set. */
    static Marketplace of(final Path settings, final Map<String, String> environment, final Transport transport) {
        String url = environment.get(ENVIRONMENT);
        if ((url == null || url.isBlank()) && settings != null && Files.isRegularFile(settings)) {
            try (var reader = Files.newBufferedReader(settings, StandardCharsets.UTF_8)) {
                final Config config = InMemoryFormat.defaultInstance().createConfig();
                config.putAll(new TomlParser().parse(reader));
                url = config.get("marketplace.url");
            } catch (final IOException | RuntimeException e) {
                throw new BuildException(settings + ": " + e.getMessage(), e);
            }
        }
        return new Marketplace(url == null || url.isBlank() ? null : url.strip().replaceAll("/+$", ""), transport);
    }

    Plugin plugin(final String id) {
        final var json = get("/api/v1/plugins/" + URLEncoder.encode(id, StandardCharsets.UTF_8), "the marketplace has no plugin " + id);
        try {
            final var plugin = JsonReader.object(json.get("plugin"));
            final var source = JsonReader.object(json.get("source"));
            final var key = JsonReader.object(json.get("key"));
            final List<Release> releases = new ArrayList<>();
            for (final Object o : JsonReader.array(json.get("versions"))) {
                final var version = JsonReader.object(o);
                if ("OK".equals(version.get("status"))) {
                    releases.add(new Release(word(version, "version"), word(version, "artifactUrl"), word(version, "sha256")));
                }
            }
            final String type = word(source, "type");
            if (!id.equals(plugin.get("id")) || !type.equals("maven") && !type.equals("github")) {
                throw new BuildException("the marketplace answered for another plugin, or with an unknown source, when asked for " + id);
            }
            final boolean maven = type.equals("maven");
            return new Plugin(id, text(plugin, "kind"), text(plugin, "name"), text(plugin, "description"), type,
                    maven ? word(source, "repositoryUrl") : null, maven ? word(source, "coordinates") : null,
                    maven ? null : word(source, "githubRepository"), word(key, "fingerprint"), maven ? text(key, "publicKey") : word(key, "publicKey"),
                    List.copyOf(releases));
        } catch (final BuildException e) {
            throw e;
        } catch (final RuntimeException e) {
            throw new BuildException("the answer of the marketplace about " + id + " is not understood", e);
        }
    }

    List<Hit> search(final String text) {
        final var json = get("/api/v1/plugins?perPage=50&search=" + URLEncoder.encode(text, StandardCharsets.UTF_8), "the marketplace has no search");
        final List<Hit> hits = new ArrayList<>();
        for (final Object o : JsonReader.array(json.get("data"))) {
            final var hit = JsonReader.object(o);
            hits.add(new Hit(text(hit, "id"), text(hit, "kind"), text(hit, "name"), text(hit, "description")));
        }
        return hits;
    }

    private Map<String, Object> get(final String path, final String missing) {
        if (url == null) {
            throw new BuildException("no marketplace is set: give its address in " + ENVIRONMENT + ", or as url in [marketplace] of ~/.nabu/settings.toml");
        }
        final URI uri = URI.create(url + path);
        final String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) && !"localhost".equals(host) && !"127.0.0.1".equals(host)) {
            throw new BuildException("the marketplace must be reached over https: " + url);
        }
        Path file = null;
        try {
            file = Files.createTempFile("nabu-marketplace", ".json");
            if (!transport.download(uri, file)) {
                throw new BuildException(missing);
            }
            return JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (final IOException e) {
            throw new BuildException("the marketplace " + url + " cannot be asked: " + e.getMessage(), e);
        } catch (final BuildException e) {
            throw e;
        } catch (final RuntimeException e) {
            throw new BuildException("the answer of the marketplace " + url + " is not understood", e);
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (final IOException e) {
                    // a leftover temporary file
                }
            }
        }
    }

    /** A text for a person: without the control characters that a terminal would obey. */
    private static String text(final Map<String, Object> map, final String name) {
        return map.get(name) instanceof String s ? s.replaceAll("[\\p{Cc}&&[^\\n]]", "") : "";
    }

    /** A value that goes into {@code nabu.lock}: one word. */
    private static String word(final Map<String, Object> map, final String name) {
        if (map.get(name) instanceof String s && !s.isEmpty() && s.chars().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            return s;
        }
        throw new BuildException("the answer of the marketplace has no usable " + name);
    }
}
