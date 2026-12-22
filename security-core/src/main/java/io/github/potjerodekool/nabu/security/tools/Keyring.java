package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The keys of the publishers of community catalogs. A catalog that a publisher of the keyring signed is {@link Trust#VERIFIED} at most (see {@link Catalog}); the
 * keyring that comes with Nabu ({@code community-keyring.txt}) holds the publishers that were reviewed, and a policy adds its own ({@code tools.publisher-keys}).
 */
public final class Keyring {

    private Keyring() {
    }

    /** The reviewed publishers that come with this Nabu: name to public key. */
    public static Map<String, String> official() {
        try (var in = Keyring.class.getResourceAsStream("community-keyring.txt")) {
            if (in == null) {
                return Map.of();
            }
            final var keys = new LinkedHashMap<String, String>();
            for (final var line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                final var hash = line.indexOf('#');
                final var text = (hash >= 0 ? line.substring(0, hash) : line).strip();
                if (text.isEmpty()) {
                    continue;
                }
                final var parts = text.split("\\s+");
                if (parts.length == 2 && parts[1].startsWith("ed25519:")) {
                    keys.put(parts[0], parts[1]);
                }
            }
            return Map.copyOf(keys);
        } catch (final IOException e) {
            return Map.of();
        }
    }

    /** The keys of the keyring that comes with Nabu and those that a policy adds. */
    public static java.util.Set<String> keys(final java.util.Set<String> fromPolicy) {
        final var all = new java.util.LinkedHashSet<>(official().values());
        all.addAll(fromPolicy);
        return all;
    }
}
