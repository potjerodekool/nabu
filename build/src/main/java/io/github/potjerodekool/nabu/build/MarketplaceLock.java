package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.MavenCoordinates;
import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.supply.KeyStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Writes what the marketplace says about a plugin to the lock, trusting its key on first use: the {@code plugin} line, and for a Maven source
 * the pin of the group and the public key in the keys of the user. A key that differs from the one of an earlier line, or from the pins that
 * the group has, is refused unless the user names it ({@code --accept-key}).
 */
final class MarketplaceLock {

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

    private final Marketplace marketplace;
    private final Path nabuHome;

    MarketplaceLock(final Marketplace marketplace, final Path nabuHome) {
        this.marketplace = marketplace;
        this.nabuHome = nabuHome;
    }

    /**
     * @param version   the version, or null for the newest that the marketplace has
     * @param acceptKey the key that the user accepts instead of the locked one, or null
     * @param notices   gets what the user should know, such as a key that is trusted now
     * @return the lock with a line for this plugin and version
     */
    LockFile record(final LockFile lock, final String id, final String version, final String acceptKey, final List<String> notices) {
        final Marketplace.Plugin plugin = marketplace.plugin(id);
        final Marketplace.Release release = plugin.releases().stream()
                .filter(r -> version == null || r.version().equals(version))
                .findFirst()
                .orElseThrow(() -> new BuildException("the marketplace has no checked version " + (version == null ? "" : version + " ") + "of " + id));
        if (!SHA.matcher(release.sha256()).matches() || !release.artifactUrl().startsWith("https://")) {
            throw new BuildException(id + ": the marketplace gives no usable hash and https address for " + release.version());
        }
        final String key = plugin.lockKey();
        final List<String> earlier = lock.plugins().stream().filter(p -> p.id().equals(id)).map(LockFile.LockedPlugin::key).distinct().toList();
        final boolean accepted = key.equals(acceptKey);
        if (!earlier.isEmpty() && !earlier.contains(key) && !accepted) {
            throw new BuildException(id + " " + release.version() + " is signed by another key than before.\n  locked: " + String.join(", ", earlier)
                    + "\n  now:    " + key + "\nIf the publisher really changed the key: nabu plugins update " + id + " --accept-key " + key);
        }

        LockFile result = lock;
        final String location;
        final String url;
        if (plugin.source().equals("maven")) {
            // the repository comes from the marketplace: never a file of this machine, or a request without TLS
            if (!plugin.repositoryUrl().startsWith("https://")) {
                throw new BuildException(id + ": the repository of the marketplace is not https: " + plugin.repositoryUrl());
            }
            final String[] ga = plugin.coordinates().split(":");
            if (ga.length != 2) {
                throw new BuildException(id + ": not groupId:artifactId: " + plugin.coordinates());
            }
            location = plugin.coordinates();
            url = plugin.repositoryUrl();
            result = pin(result, id, ga[0], plugin, earlier, accepted, notices);
        } else {
            location = plugin.githubRepository();
            url = release.artifactUrl();
            if (earlier.isEmpty() || accepted) {
                notices.add(id + ": trusting key " + key + " (first use)");
            }
        }
        final var lines = new ArrayList<>(result.plugins());
        lines.removeIf(p -> p.id().equals(id) && p.version().equals(release.version()));
        lines.add(new LockFile.LockedPlugin(id, release.version(), plugin.source(), location, url, key, release.sha256()));
        return result.withPlugins(lines);
    }

    private LockFile pin(final LockFile lock, final String id, final String group, final Marketplace.Plugin plugin, final List<String> earlier,
                         final boolean accepted, final List<String> notices) {
        final String fingerprint = plugin.keyFingerprint();
        final LockFile.Pin pin;
        try {
            pin = new LockFile.Pin(group, fingerprint);
        } catch (final IllegalArgumentException e) {
            throw new BuildException(id + ": " + e.getMessage(), e);
        }
        final List<String> pinned = lock.pinsOf(group);
        if (!pinned.isEmpty() && !pinned.contains(fingerprint) && !accepted) {
            throw new BuildException(id + ": nabu.lock pins " + String.join(", ", pinned) + " for " + group + ", and the marketplace names key " + fingerprint
                    + ".\nIf that key may sign " + group + ": nabu plugins update " + id + " --accept-key " + fingerprint);
        }
        final byte[] data = plugin.publicKey().getBytes(StandardCharsets.UTF_8);
        try {
            final var keys = new KeyStore(nabuHome);
            // a key that is there may know of a revocation: it stays
            if (keys.read(fingerprint) == null) {
                if (!PgpKeys.holds(data, fingerprint)) {
                    throw new BuildException(id + ": the public key of the marketplace is not the key " + fingerprint);
                }
                keys.write(fingerprint, PgpKeys.extract(data, fingerprint));
            }
        } catch (final IOException | RuntimeException e) {
            if (e instanceof BuildException build) {
                throw build;
            }
            throw new BuildException(id + ": the key " + fingerprint + " cannot be kept: " + e.getMessage(), e);
        }
        if (pinned.contains(fingerprint)) {
            return lock;
        }
        notices.add(id + ": trusting key " + fingerprint + " for " + group + " (first use)");
        final var pins = new ArrayList<>(lock.pins());
        // the key that this plugin replaces is not trusted any longer
        pins.removeIf(p -> accepted && p.group().equals(group) && earlier.contains(p.fingerprint()));
        pins.add(pin);
        return lock.withPins(pins);
    }

    /** The compiler knows a plugin by the {@code <id>} of its plugin.xml: one of the jars must have the id that was asked for. */
    static void checkId(final String id, final List<Path> jars) {
        for (final Path file : jars) {
            try (var jar = new java.util.jar.JarFile(file.toFile())) {
                final var entry = jar.getEntry("plugin.xml");
                if (entry == null) {
                    continue;
                }
                final var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
                // a plugin.xml of a downloaded jar: no DOCTYPE, so no entities
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                try (var in = jar.getInputStream(entry)) {
                    final var root = factory.newDocumentBuilder().parse(in).getDocumentElement();
                    for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                        if (node.getNodeName().equals("id") && node.getTextContent().strip().equals(id)) {
                            return;
                        }
                    }
                }
            } catch (final IOException | javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
                throw new BuildException(id + ": " + file.getFileName() + " cannot be read: " + e.getMessage(), e);
            }
        }
        throw new BuildException(id + ": the plugin has no plugin.xml with this <id>");
    }

    static MavenCoordinates coordinates(final LockFile.LockedPlugin plugin) {
        final String[] ga = plugin.location().split(":");
        return new MavenCoordinates(ga[0], ga[1], plugin.version(), null, "jar");
    }
}
