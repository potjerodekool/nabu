package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
        final var keys = new LinkedHashMap<String, String>();
        entries().forEach(e -> keys.put(e.name(), e.key()));
        return Map.copyOf(keys);
    }

    /** A publisher of the keyring: the name, the key and the <b>review</b> (the address of the pull request that holds it). */
    public record Entry(String name, String key, String review) {
    }

    /**
     * The entries of {@code community-keyring.txt}: {@code <name> <ed25519:key> <review>} where the review is the address (https) of the pull request that names what was reviewed.
     * A line without a review, or with a review that is not an https address, is not an entry: a publisher is only in the keyring after a review that can be looked up.
     */
    public static List<Entry> entries() {
        try (var in = Keyring.class.getResourceAsStream("community-keyring.txt")) {
            return in == null ? List.of() : parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (final IOException e) {
            return List.of();
        }
    }

    static List<Entry> parse(final String text) {
        final var entries = new ArrayList<Entry>();
        for (final var line : text.split("\\R")) {
            final var hash = line.indexOf('#');
            final var content = (hash >= 0 ? line.substring(0, hash) : line).strip();
            if (content.isEmpty()) {
                continue;
            }
            final var parts = content.split("\\s+");
            if (parts.length == 3 && parts[1].startsWith("ed25519:") && parts[2].startsWith("https://") && parts[2].length() > "https://".length()) {
                entries.add(new Entry(parts[0], parts[1], parts[2]));
            }
        }
        return List.copyOf(entries);
    }

    /** The keys of the keyring that comes with Nabu and those that a policy adds. */
    public static java.util.Set<String> keys(final java.util.Set<String> fromPolicy) {
        final var all = new java.util.LinkedHashSet<>(official().values());
        all.addAll(fromPolicy);
        return all;
    }
}
