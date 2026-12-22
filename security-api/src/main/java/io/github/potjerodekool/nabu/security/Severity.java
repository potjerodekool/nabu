package io.github.potjerodekool.nabu.security;

/** How serious a finding is. The order is the order of the constants: {@link #INFO} is the lowest. */
public enum Severity {
    INFO, LOW, MEDIUM, HIGH, CRITICAL;

    /** True if this severity is the same as {@code other} or higher. */
    public boolean atLeast(final Severity other) {
        return compareTo(other) >= 0;
    }
}
