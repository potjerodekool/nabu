package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.GateOutcome;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.GateResult;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.ExemptionEvaluation;

import java.util.ArrayList;
import java.util.List;

/**
 * Judges the findings of a phase with the effective policy.
 *
 * <ul>
 *   <li>An open finding whose severity is in {@code gates.<phase>.block-on} is a {@link GateOutcome#FAIL}.</li>
 *   <li>An open finding of a lower severity, a finding with an accepted exception and an exception that is not valid or not needed are
 *       {@link GateOutcome#WARN}: they are in the reasons, they do not block.</li>
 *   <li>What could not be checked completely makes the gate {@link GateOutcome#INCOMPLETE}, however few findings there are. A
 *       finding that fails is not hidden by it (FAIL is worse than INCOMPLETE).</li>
 *   <li>Whether the outcome blocks depends on {@code gates.<phase>.mandatory}: {@link GateOutcome#blocks}. A gate that is not mandatory
 *       reports and does not stop anything.</li>
 * </ul>
 */
public final class GateEngine {

    /**
     * @param gate     the judgement, with the reasons
     * @param findings the findings, with the status that the exceptions gave them
     * @param blocks   true if the lifecycle phase must stop
     */
    public record Judgement(GateResult gate, List<SecurityFinding> findings, boolean blocks) {
    }

    private GateEngine() {
    }

    /**
     * @param findings   the findings, after the exceptions have been applied ({@link ExemptionEvaluation})
     * @param incomplete what could not be checked
     * @param problems   the exceptions that were not used
     * @param notes      remarks that go in the reasons and do not change the outcome (a check that the policy switched off)
     */
    public static Judgement judge(final EffectivePolicy policy, final GatePhase phase, final List<SecurityFinding> findings,
                                  final List<String> incomplete, final List<ExemptionEvaluation.Problem> problems, final List<String> notes) {
        return judge(policy, phase, findings, incomplete, problems, notes, List.of());
    }

    /**
     * @param failures conditions that are not met and that no severity set and no exception can turn into a warning: a repository that
     *                 is not allowed, a signature that is missing or does not verify
     */
    public static Judgement judge(final EffectivePolicy policy, final GatePhase phase, final List<SecurityFinding> findings,
                                  final List<String> incomplete, final List<ExemptionEvaluation.Problem> problems, final List<String> notes,
                                  final List<String> failures) {
        return judge(policy, phase, findings, incomplete, problems, notes, failures, List.of());
    }

    /** @param warnings conditions that are not met and that the policy only wants to hear about ({@code dependencies.require-signature = "warn"}): the outcome is WARN at least */
    public static Judgement judge(final EffectivePolicy policy, final GatePhase phase, final List<SecurityFinding> findings,
                                  final List<String> incomplete, final List<ExemptionEvaluation.Problem> problems, final List<String> notes,
                                  final List<String> failures, final List<String> warnings) {
        final var reasons = new ArrayList<String>();
        var outcome = GateOutcome.PASS;
        for (final var warning : warnings) {
            outcome = outcome.combine(GateOutcome.WARN);
            reasons.add("warning: " + warning);
        }
        for (final var failure : failures) {
            outcome = outcome.combine(GateOutcome.FAIL);
            reasons.add("FAIL: " + failure);
        }
        final var blockOn = policy.blockOn(phase);
        for (final var finding : findings) {
            final var subject = finding.vulnerabilityId() != null
                    ? finding.vulnerabilityId() + " in " + finding.componentId()
                    : finding.ruleId() + (finding.location() == null ? "" : " at " + finding.location()) + " (" + finding.sourceTool() + ")";
            final var what = finding.severity() + " " + subject
                    + " [" + finding.fingerprint().substring(0, 12) + "]"
                    + (finding.remediation() == null ? "" : ": " + finding.remediation())
                    + (finding.exploited() ? " (actively exploited: in the CISA KEV catalog)" : "");
            if (finding.status() == FindingStatus.EXCEPTED) {
                outcome = outcome.combine(GateOutcome.WARN);
                final var exemption = policy.exemptions().stream().map(e -> e.exemption())
                        .filter(e -> e.fingerprint().equals(finding.fingerprint())).findFirst().orElse(null);
                reasons.add("accepted: " + what + (exemption == null ? "" : " (exception: " + exemption.reason() + "; owner " + exemption.owner()
                        + "; until " + exemption.expires() + ")"));
            } else if (finding.status() == FindingStatus.OPEN
                    && (blockOn.contains(finding.severity()) || finding.exploited() && policy.blockExploited(phase))) {
                outcome = outcome.combine(GateOutcome.FAIL);
                reasons.add("FAIL: " + what);
            } else if (finding.status() == FindingStatus.OPEN) {
                outcome = outcome.combine(GateOutcome.WARN);
                reasons.add("warning (" + finding.severity() + " is not in " + "gates." + phase.name().toLowerCase(java.util.Locale.ROOT)
                        + ".block-on): " + what);
            }
        }
        for (final var problem : problems) {
            outcome = outcome.combine(GateOutcome.WARN);
            reasons.add("exception " + problem.kind().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + ": " + problem.message());
        }
        for (final var reason : incomplete) {
            outcome = outcome.combine(GateOutcome.INCOMPLETE);
            reasons.add("INCOMPLETE: " + reason);
        }
        reasons.addAll(notes);
        final boolean mandatory = policy.mandatory(phase);
        return new Judgement(new GateResult(phase, outcome, reasons), findings, outcome.blocks(mandatory));
    }
}
