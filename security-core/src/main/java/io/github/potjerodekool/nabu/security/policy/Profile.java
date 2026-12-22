package io.github.potjerodekool.nabu.security.policy;

/** The security profile, from the least strict to the strictest. */
public enum Profile {
    BASIC, STANDARD, STRICT;

    public static Profile parse(final String text) {
        for (final var profile : values()) {
            if (profile.name().equalsIgnoreCase(text)) {
                return profile;
            }
        }
        return null;
    }

    /** The spelling in a file. */
    public String toml() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
