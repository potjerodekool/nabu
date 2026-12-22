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
 * @param data        what the result rests on, as name and value in the order given (the state of the vulnerability database: its sources,
 *                    when each was downloaded, how many records); may be empty. A reader of the report can see how old the data was.
 */
public record SecurityReport(String toolName,
                             String toolVersion,
                             Instant generatedAt,
                             List<SecurityFinding> findings,
                             List<GateResult> gates,
                             List<String> incomplete,
                             java.util.Map<String, String> data) {

    public SecurityReport {
        if (toolName == null || toolVersion == null || generatedAt == null) {
            throw new IllegalArgumentException("toolName, toolVersion and generatedAt are required");
        }
        findings = findings == null ? List.of() : List.copyOf(findings);
        gates = gates == null ? List.of() : List.copyOf(gates);
        incomplete = incomplete == null ? List.of() : List.copyOf(incomplete);
        data = data == null ? java.util.Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(data));
    }

    /** A report without data. */
    public SecurityReport(final String toolName, final String toolVersion, final Instant generatedAt, final List<SecurityFinding> findings,
                          final List<GateResult> gates, final List<String> incomplete) {
        this(toolName, toolVersion, generatedAt, findings, gates, incomplete, null);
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
