package io.github.potjerodekool.nabu.security.tools;

import java.util.Locale;

/**
 * The trust level of a tool (see the decisions of #230). Signing proves origin and integrity, not that a tool is safe.
 *
 * <ul>
 *   <li>{@link #OFFICIAL}: in the catalog of a Nabu release, signed with its key.</li>
 *   <li>{@link #VERIFIED}: signed by a key of the keyring that Nabu maintains, after review.</li>
 *   <li>{@link #UNVERIFIED}: anything else. Installed only with the consent of the user for this tool, version and hash, and <b>run only
 *       in a runtime that isolates</b>; the local process runtime does not, so such a tool is not run there.</li>
 * </ul>
 */
public enum Trust {
    OFFICIAL, VERIFIED, UNVERIFIED;

    public static Trust parse(final String text) {
        for (final var t : values()) {
            if (t.name().equalsIgnoreCase(text)) {
                return t;
            }
        }
        return null;
    }

    public boolean needsIsolation() {
        return this == UNVERIFIED;
    }

    public String lower() {
        return name().toLowerCase(Locale.ROOT);
    }
}
