package io.github.potjerodekool.nabu.security.policy;

/** The layers of the configuration, from the one with the highest authority to the lowest. Nabu's defaults are below all of them. */
public enum LayerKind {
    /** Minimum requirements of the organization. */
    ORGANIZATION,
    /** The project: additions and stricter rules. */
    PROJECT,
    /** The developer's own preferences and extra checks. */
    DEVELOPER
}
