package io.github.potjerodekool.nabu.security.policy;

import java.time.LocalDate;

/**
 * An exception to {@code dependencies.require-signature} for one group or one artifact (for the artifacts of Maven Central that are published without a
 * signature, or with a key that cannot be checked). It always has an owner, a reason and a last day.
 *
 * @param artifact {@code <groupId>} (every artifact of the group) or {@code <groupId>:<artifactId>}
 * @param reason   why the artifact may be unsigned
 * @param owner    who answers for it
 * @param expires  the last day on which it counts
 */
public record SignatureExemption(String artifact, String reason, String owner, LocalDate expires) {

    /** True if the exception still counts on this day. */
    public boolean isActiveOn(final LocalDate today) {
        return !expires.isBefore(today);
    }

    /** True if this exception is for the artifact {@code groupId:artifactId}. */
    public boolean covers(final String groupId, final String artifactId) {
        return artifact.equals(groupId) || artifact.equals(groupId + ":" + artifactId);
    }
}
