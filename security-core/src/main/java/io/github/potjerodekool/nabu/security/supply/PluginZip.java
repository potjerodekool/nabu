package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/**
 * The zip of a plugin of a GitHub release: it is the file that the lock has (its hash), signed with the key of the lock, and holds jars at the
 * top and in {@code lib/}.
 */
public final class PluginZip {

    private static final Pattern JAR = Pattern.compile("(lib/)?[A-Za-z0-9_+-][A-Za-z0-9_.+-]*\\.jar");
    private static final long MAX_UNPACKED = 200L * 1024 * 1024;

    private PluginZip() {
    }

    /**
     * Unpacks the jars to {@code target}, again every time: a jar that was changed there is not used. A zip with another hash is deleted.
     *
     * @return the jars, sorted
     * @throws SupplyException when the zip is not what the lock says, or cannot be read
     */
    public static List<Path> jars(final String id, final Path zip, final Path signature, final String sha256, final String key, final Path target) {
        try {
            if (!Signatures.sha256(zip).equals(sha256)) {
                Files.delete(zip);
                throw new SupplyException(id + ": " + zip.getFileName() + " is not the file that the lock has (sha256 " + sha256 + ")");
            }
            final var verified = Signatures.verify(zip, signature, Set.of(key));
            if (!verified.valid()) {
                throw new SupplyException(id + ": " + verified.message());
            }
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
                        throw new SupplyException(id + ": the zip is too large when unpacked");
                    }
                    final Path jar = target.resolve(entry.getName()).normalize();
                    if (!jar.startsWith(target.normalize())) {
                        throw new SupplyException(id + ": the zip holds a jar outside itself: " + entry.getName());
                    }
                    Files.createDirectories(jar.getParent());
                    Files.write(jar, content);
                    jars.add(jar);
                }
            }
            if (jars.isEmpty()) {
                throw new SupplyException(id + ": the zip holds no jar");
            }
            jars.sort(null);
            return jars;
        } catch (final IOException e) {
            throw new SupplyException(id + ": " + e.getMessage());
        }
    }
}
