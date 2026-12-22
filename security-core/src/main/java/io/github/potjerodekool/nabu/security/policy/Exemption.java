package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.SecurityFinding;

import java.time.LocalDate;

/**
 * An exception for one finding: it names the fingerprint of that finding exactly. It does not cover other findings, and it does not
 * cover the same vulnerability in another component or version (the fingerprint has the component in it).
 *
 * @param fingerprint the fingerprint of the finding (64 hexadecimal characters)
 * @param reason      why the finding is accepted
 * @param owner       who answers for it
 * @param scope       {@code project}, or {@code module:<name>} for one module
 * @param expires     the last day on which it counts
 * @param approvedBy  the role that approved it, or null
 */
public record Exemption(String fingerprint, String reason, String owner, String scope, LocalDate expires, String approvedBy) {

    public static final String PROJECT_SCOPE = "project";

    /** True if the exception still counts on this day. */
    public boolean isActiveOn(final LocalDate today) {
        return !expires.isBefore(today);
    }

    /** True if this exception is for this finding in this scope ({@code project}, or the scope of the module that is built). */
    public boolean covers(final SecurityFinding finding, final String buildScope) {
        return fingerprint.equals(finding.fingerprint()) && (scope.equals(PROJECT_SCOPE) || scope.equals(buildScope));
    }
}
