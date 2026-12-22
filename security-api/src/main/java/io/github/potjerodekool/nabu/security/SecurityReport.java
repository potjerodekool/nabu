package io.github.potjerodekool.nabu.security;

import java.time.Instant;
import java.util.List;

/**
 * Everything a report says.
 *
 * @param toolName    the name of the program that made the report
 * @param toolVersion its version
 * @param generatedAt when
 * @param findings    the findings
 * @param gates       the judgements of the gates (may be empty)
 * @param incomplete  what could not be done completely (empty if all of it was)
 */
public record SecurityReport(String toolName,
                             String toolVersion,
                             Instant generatedAt,
                             List<SecurityFinding> findings,
                             List<GateResult> gates,
                             List<String> incomplete) {

    public SecurityReport {
        if (toolName == null || toolVersion == null || generatedAt == null) {
            throw new IllegalArgumentException("toolName, toolVersion and generatedAt are required");
        }
        findings = findings == null ? List.of() : List.copyOf(findings);
        gates = gates == null ? List.of() : List.copyOf(gates);
        incomplete = incomplete == null ? List.of() : List.copyOf(incomplete);
    }

    /** The outcome of all gates together; with no gate and nothing incomplete it is a pass. */
    public GateOutcome outcome() {
        var result = incomplete.isEmpty() ? GateOutcome.PASS : GateOutcome.INCOMPLETE;
        for (final var gate : gates) {
            result = result.combine(gate.outcome());
        }
        return result;
    }
}
