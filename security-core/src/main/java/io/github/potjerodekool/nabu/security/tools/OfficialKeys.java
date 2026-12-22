package io.github.potjerodekool.nabu.security.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Set;

/** The public keys that sign the official catalog of tools: the file {@code official-keys.txt} that is part of this Nabu. */
public final class OfficialKeys {

    private OfficialKeys() {
    }

    public static Set<String> keys() {
        try (var in = OfficialKeys.class.getResourceAsStream("official-keys.txt")) {
            if (in == null) {
                return Set.of();
            }
            final var keys = new LinkedHashSet<String>();
            for (final var line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                final var text = line.strip();
                if (!text.isEmpty() && !text.startsWith("#")) {
                    keys.add(text);
                }
            }
            return Set.copyOf(keys);
        } catch (final IOException e) {
            return Set.of();
        }
    }
}
