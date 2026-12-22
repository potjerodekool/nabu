package io.github.potjerodekool.nabu.security;

/**
 * The result of a gate or of one check.
 *
 * <p>{@link #INCOMPLETE} is <b>not</b> a pass: a required check that could not run completely (a missing scanner, a mandatory
 * database that is too old, an analysis that failed) is shown as such, and for a mandatory check it blocks like a failure.
 */
public enum GateOutcome {
    /** All mandatory conditions are met. */
    PASS,
    /** There are findings that do not block. */
    WARN,
    /** A required check could not be run completely. */
    INCOMPLETE,
    /** A mandatory condition is not met. */
    FAIL;

    /**
     * The outcome of two checks together: the worse one. {@code FAIL} beats {@code INCOMPLETE}, which beats {@code WARN}, which beats
     * {@code PASS}. Nothing that is not {@code PASS} turns into {@code PASS} by being combined with another outcome.
     */
    public GateOutcome combine(final GateOutcome other) {
        return compareTo(other) >= 0 ? this : other;
    }

    /** The outcome of no checks at all is a pass; use {@link #combine} to add checks. */
    public static GateOutcome of(final Iterable<GateOutcome> outcomes) {
        var result = PASS;
        for (final var outcome : outcomes) {
            result = result.combine(outcome);
        }
        return result;
    }

    /** True only for {@link #PASS}. */
    public boolean isPass() {
        return this == PASS;
    }

    /**
     * True if this outcome stops the lifecycle phase. {@code FAIL} and {@code INCOMPLETE} do; {@code WARN} does not. A check that is not
     * mandatory never blocks.
     */
    public boolean blocks(final boolean mandatory) {
        return mandatory && (this == FAIL || this == INCOMPLETE);
    }
}
