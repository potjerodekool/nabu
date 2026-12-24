package io.github.potjerodekool.nabu.security.policy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * The revocation list of the organization as a file ({@code dependencies.revoked-keys-file}): one primary key per line, as the full fingerprint of 40 hexadecimal characters (spaces
 * inside it and capitals are fine), then, if wanted, a reason after a space; empty lines and lines that start with {@code #} are comments. A line that is anything else is an error
 * with its line number, and not skipped: a list that is silently shorter than it was meant to be is worse than no list.
 */
public final class RevokedKeysFile {

    private static final Pattern LINE = Pattern.compile("((?:[0-9A-Fa-f][ ]?){39}[0-9A-Fa-f])(?:\\s+(.*))?");

    private RevokedKeysFile() {
    }

    /** The keys of the file (full fingerprints, lower case).
     * @throws IllegalArgumentException if the file cannot be read or has a line that is not a key */
    public static Set<String> read(final Path file) {
        final String text;
        try {
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new IllegalArgumentException("the revocation list " + file + " cannot be read: " + e.getMessage());
        }
        final var keys = new TreeSet<String>();
        int number = 0;
        for (final var raw : text.split("\r?\n", -1)) {
            number++;
            final var line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final var matcher = LINE.matcher(line);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("the revocation list " + file + ", line " + number + ": expected the full fingerprint of a primary key (40 hexadecimal characters; a key id would "
                        + "never match a pinned key), then perhaps a reason; found \"" + (line.length() > 60 ? line.substring(0, 60) + "..." : line) + "\"");
            }
            keys.add(matcher.group(1).replace(" ", "").toLowerCase(Locale.ROOT));
        }
        return Set.copyOf(keys);
    }

    /**
     * Every key that the policy has withdrawn its trust from: {@code dependencies.revoked-keys} and the keys of {@code dependencies.revoked-keys-file}.
     * @throws IllegalArgumentException if the file cannot be read or is not a list of keys
     */
    public static Set<String> all(final EffectivePolicy policy) {
        final var file = policy.revokedDependencyKeysFile();
        if (file == null) {
            return policy.revokedDependencyKeys();
        }
        final var all = new TreeSet<>(policy.revokedDependencyKeys());
        all.addAll(read(Path.of(file)));
        return Set.copyOf(all);
    }
}
