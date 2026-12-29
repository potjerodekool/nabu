package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.supply.PluginZip;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import io.github.potjerodekool.nabu.security.supply.SupplyException;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The plugin of a GitHub release: the zip of the lock line, checked against its hash and its {@code .nabu-sig}, and the jars in it (at the top
 * and in {@code lib/}).
 */
final class GitHubPlugin {

    private static final Pattern JAR = Pattern.compile("(lib/)?[A-Za-z0-9_+-][A-Za-z0-9_.+-]*\\.jar");

    private GitHubPlugin() {
    }

    static List<Path> jars(final LockFile.LockedPlugin plugin, final Path cacheRoot, final Transport transport, final boolean offline) {
        final String url = plugin.url();
        final String name = url.substring(url.lastIndexOf('/') + 1);
        if (!url.startsWith("https://") || !JAR.matcher(name.replaceAll("\\.zip$", ".jar")).matches()) {
            throw new BuildException(plugin.id() + ": not an https address of a file: " + url);
        }
        // by hash, so that a file in the cache is the one of this line or is not used
        final Path directory = cacheRoot.resolve(".plugins").resolve(plugin.sha256());
        final Path zip = directory.resolve(name);
        final Path signature = directory.resolve(name + Signatures.SUFFIX);
        try {
            if (!Files.isRegularFile(zip) || !Files.isRegularFile(signature)) {
                if (offline) {
                    throw new BuildException(plugin.id() + " " + plugin.version() + " is not in the cache, and --offline does not download it");
                }
                Files.createDirectories(directory);
                download(transport, url, zip);
                download(transport, url + Signatures.SUFFIX, signature);
            }
            try {
                return PluginZip.jars(plugin.id(), zip, signature, plugin.sha256(), plugin.key(), directory.resolve("jars"));
            } catch (final SupplyException e) {
                throw new BuildException(e.getMessage(), e);
            }
        } catch (final IOException e) {
            throw new BuildException(plugin.id() + ": " + e.getMessage(), e);
        }
    }

    private static void download(final Transport transport, final String url, final Path target) throws IOException {
        final Path part = target.resolveSibling(target.getFileName() + ".part");
        try {
            if (!transport.download(URI.create(url), part)) {
                throw new BuildException("not found: " + url);
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
