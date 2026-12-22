package io.github.potjerodekool.nabu.security;

/** What became of a finding. A fingerprint that was seen before is {@link #OPEN} again until a policy says otherwise. */
public enum FindingStatus {
    /** Found and not handled. */
    OPEN,
    /** Covered by an exception (a reason, an owner, a scope and an expiry date; see the policy). */
    EXCEPTED,
    /** Not found any more in a later scan. */
    RESOLVED
}
