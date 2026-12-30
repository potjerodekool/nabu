package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.supply.Signatures;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/**
 * The plugin of a GitHub release: the zip of the lock line, checked against its hash and its {@code .nabu-sig}, and the jars in it (at the top
 * and in {@code lib/}).
 */
final class GitHubPlugin {

    private static final Pattern JAR = Pattern.compile("(lib/)?[A-Za-z0-9_+-][A-Za-z0-9_.+-]*\\.jar");
    private static final long MAX_UNPACKED = 200L * 1024 * 1024;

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
            if (!Signatures.sha256(zip).equals(plugin.sha256())) {
                Files.delete(zip);
                throw new BuildException(plugin.id() + ": " + url + " is not the file that the lock has (sha256 " + plugin.sha256() + ")");
            }
            final var verified = Signatures.verify(zip, signature, Set.of(plugin.key()));
            if (!verified.valid()) {
                throw new BuildException(plugin.id() + ": " + verified.message());
            }
            return unpack(plugin, zip, directory.resolve("jars"));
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

    /** Unpacked again every time, from the checked zip: a jar that was changed in the cache is not used. */
    private static List<Path> unpack(final LockFile.LockedPlugin plugin, final Path zip, final Path target) throws IOException {
        final List<Path> jars = new ArrayList<>();
        long budget = MAX_UNPACKED;
        try (var in = new ZipInputStream(Files.newInputStream(zip))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (entry.isDirectory() || !JAR.matcher(entry.getName()).matches()) {
                    continue;
                }
                final byte[] content = in.readNBytes((int) budget + 1);
                budget -= content.length;
                if (budget < 0) {
                    throw new BuildException(plugin.id() + ": the zip is too large when unpacked");
                }
                final Path jar = target.resolve(entry.getName()).normalize();
                if (!jar.startsWith(target.normalize())) {
                    throw new BuildException(plugin.id() + ": the zip holds a jar outside itself: " + entry.getName());
                }
                Files.createDirectories(jar.getParent());
                Files.write(jar, content);
                jars.add(jar);
            }
        }
        if (jars.isEmpty()) {
            throw new BuildException(plugin.id() + ": the zip holds no jar");
        }
        jars.sort(null);
        return jars;
    }
}
