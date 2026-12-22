package io.github.potjerodekool.nabu.security;

import java.util.List;

/**
 * The judgement of one gate.
 *
 * @param phase   the phase
 * @param outcome the outcome
 * @param reasons what decided it, in words (empty for a plain pass)
 */
public record GateResult(GatePhase phase, GateOutcome outcome, List<String> reasons) {

    public GateResult {
        if (phase == null || outcome == null) {
            throw new IllegalArgumentException("phase and outcome are required");
        }
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }
}
