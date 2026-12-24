package io.github.potjerodekool.nabu.security.policy;

import java.util.Locale;

/** What the policy does with the OpenPGP signatures of dependencies ({@code dependencies.require-signature}); later values are stricter. */
public enum SignatureMode {
    /** Nothing is checked (the default). */
    OFF,
    /** A signature that is missing or does not verify is a warning. */
    WARN,
    /** A signature that does not verify fails the gate; one that cannot be checked makes it INCOMPLETE. */
    FAIL;

    public String toml() {
        return name().toLowerCase(Locale.ROOT);
    }

    static SignatureMode parse(final String text) {
        for (final var mode : values()) {
            if (mode.toml().equals(text)) {
                return mode;
            }
        }
        return null;
    }
}
