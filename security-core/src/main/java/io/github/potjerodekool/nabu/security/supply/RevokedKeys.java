package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Keys that are not trusted any more: the file {@code revoked-keys.txt} that is part of this Nabu, plus those of {@code signing.revoked-keys} of a policy. A
 * revocation names a public key ({@code ed25519:<base64>}) or its key id; it wins over every list of trusted keys.
 */
public final class RevokedKeys {

    private RevokedKeys() {
    }

    /** The revocations that come with this Nabu. */
    public static Set<String> official() {
        try (var in = RevokedKeys.class.getResourceAsStream("revoked-keys.txt")) {
            if (in == null) {
                return Set.of();
            }
            final var keys = new LinkedHashSet<String>();
            for (final var line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                final var hash = line.indexOf('#');
                final var text = (hash >= 0 ? line.substring(0, hash) : line).strip();
                if (!text.isEmpty()) {
                    keys.add(text);
                }
            }
            return Set.copyOf(keys);
        } catch (final IOException e) {
            return Set.of();
        }
    }

    /** Whether the key (its text, or its id) is in the revocations. */
    public static boolean contains(final Set<String> revoked, final String publicKey) {
        return revoked.contains(publicKey) || revoked.contains(KeyFiles.keyId(publicKey));
    }

    /** The revocations of this Nabu and those that are given. */
    public static Set<String> with(final Set<String> more) {
        final var all = new LinkedHashSet<>(official());
        all.addAll(more);
        return all;
    }
}
