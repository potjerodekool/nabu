package io.github.potjerodekool.nabu.security;

import java.util.List;

/**
 * The result of an analysis: the findings, and what it could not do. <b>An analysis that could not run completely says so in
 * {@code incomplete}</b>; the gate then treats it as {@link GateOutcome#INCOMPLETE} and not as a pass, however few findings there are.
 *
 * @param findings   what it found
 * @param incomplete the reasons why it is not complete (a missing tool, a database that is too old); empty if it is complete
 */
public record AnalysisResult(List<SecurityFinding> findings, List<String> incomplete) {

    public AnalysisResult {
        findings = findings == null ? List.of() : List.copyOf(findings);
        incomplete = incomplete == null ? List.of() : List.copyOf(incomplete);
    }

    public static AnalysisResult complete(final List<SecurityFinding> findings) {
        return new AnalysisResult(findings, List.of());
    }

    public static AnalysisResult incomplete(final String reason) {
        return new AnalysisResult(List.of(), List.of(reason));
    }

    public boolean isComplete() {
        return incomplete.isEmpty();
    }
}
