package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.SecurityFinding;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Applies the exceptions to findings. A finding with a valid exception becomes {@link FindingStatus#EXCEPTED}; the other findings are
 * not touched. An exception that cannot be used is not applied and is reported as a problem, so that the gate can fail on it (an
 * expired exception is evaluated again and can fail a gate).
 *
 * @param findings the findings, with the status that the exceptions give them
 * @param problems the exceptions that are not valid or not needed
 */
public record ExemptionEvaluation(List<SecurityFinding> findings, List<Problem> problems) {

    /** Why an exception is not used. */
    public enum Kind {
        /** The last day has passed: the finding is open again. */
        EXPIRED,
        /** It lasts longer than {@code exception-policy.max-days} allows. */
        TOO_LONG,
        /** The organization names the roles that may approve, and this exception has none of them. */
        NOT_APPROVED,
        /** No finding of this scan has this fingerprint: the exception is out of date and can be removed. */
        UNUSED
    }

    public record Problem(Kind kind, EffectivePolicy.SourcedExemption exemption, String message) {
    }

    /**
     * @param policy     the effective policy (the exceptions, the longest time and the roles that approve)
     * @param findings   the findings of this scan
     * @param buildScope {@code module:<name>} of the module that is checked, or {@code project}
     * @param today      the day on which it is judged
     */
    public static ExemptionEvaluation evaluate(final EffectivePolicy policy, final List<SecurityFinding> findings,
                                               final String buildScope, final LocalDate today) {
        final var problems = new ArrayList<Problem>();
        final var valid = new ArrayList<EffectivePolicy.SourcedExemption>();
        final var roles = policy.approverRoles();
        for (final var sourced : policy.exemptions()) {
            final var e = sourced.exemption();
            if (!e.isActiveOn(today)) {
                problems.add(new Problem(Kind.EXPIRED, sourced, "the exception for " + short12(e) + " expired on " + e.expires()
                        + " (owner " + e.owner() + ", " + sourced.origin() + ")"));
            } else if (ChronoUnit.DAYS.between(today, e.expires()) > policy.maxExceptionDays()) {
                problems.add(new Problem(Kind.TOO_LONG, sourced, "the exception for " + short12(e) + " lasts until " + e.expires()
                        + ", which is more than the " + policy.maxExceptionDays() + " days that "
                        + policy.origin("exception-policy.max-days") + " allows"));
            } else if (!roles.isEmpty() && (e.approvedBy() == null || !roles.contains(e.approvedBy()))) {
                problems.add(new Problem(Kind.NOT_APPROVED, sourced, "the exception for " + short12(e) + " needs approved-by to be one of "
                        + new java.util.TreeSet<>(roles) + " (" + policy.origin("exception-policy.approver-roles") + ")"));
            } else {
                valid.add(sourced);
            }
        }
        final var used = new HashSet<EffectivePolicy.SourcedExemption>();
        final var result = new ArrayList<SecurityFinding>();
        for (final var finding : findings) {
            var status = finding;
            for (final var sourced : valid) {
                if (sourced.exemption().covers(finding, buildScope)) {
                    status = finding.withStatus(FindingStatus.EXCEPTED);
                    used.add(sourced);
                    break;
                }
            }
            result.add(status);
        }
        final Set<String> fingerprints = new HashSet<>();
        for (final var finding : findings) {
            fingerprints.add(finding.fingerprint());
        }
        for (final var sourced : valid) {
            if (!used.contains(sourced) && !fingerprints.contains(sourced.exemption().fingerprint())) {
                problems.add(new Problem(Kind.UNUSED, sourced, "the exception for " + short12(sourced.exemption())
                        + " matches no finding of this scan (" + sourced.origin() + ")"));
            }
        }
        return new ExemptionEvaluation(result, problems);
    }

    private static String short12(final Exemption e) {
        return e.fingerprint().substring(0, 12);
    }
}
