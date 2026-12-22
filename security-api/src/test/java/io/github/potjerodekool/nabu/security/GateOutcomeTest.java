package io.github.potjerodekool.nabu.security;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GateOutcomeTest {

    @Test
    void combineGivesTheWorseOutcomeForEveryPair() {
        for (final var a : GateOutcome.values()) {
            for (final var b : GateOutcome.values()) {
                final var expected = a.ordinal() >= b.ordinal() ? a : b;
                assertEquals(expected, a.combine(b), a + " + " + b);
                assertEquals(a.combine(b), b.combine(a), "symmetric: " + a + " + " + b);
            }
        }
    }

    @Test
    void incompleteIsNeverAPassWhateverItIsCombinedWith() {
        for (final var other : GateOutcome.values()) {
            assertFalse(GateOutcome.INCOMPLETE.combine(other).isPass(), "INCOMPLETE + " + other);
            assertFalse(other.combine(GateOutcome.INCOMPLETE).isPass(), other + " + INCOMPLETE");
        }
        assertEquals(GateOutcome.INCOMPLETE, GateOutcome.PASS.combine(GateOutcome.INCOMPLETE));
        assertEquals(GateOutcome.INCOMPLETE, GateOutcome.WARN.combine(GateOutcome.INCOMPLETE));
    }

    @Test
    void failBeatsEverything() {
        for (final var other : GateOutcome.values()) {
            assertEquals(GateOutcome.FAIL, GateOutcome.FAIL.combine(other));
        }
    }

    @Test
    void onlyPassIsAPass() {
        assertTrue(GateOutcome.PASS.isPass());
        assertFalse(GateOutcome.WARN.isPass());
        assertFalse(GateOutcome.INCOMPLETE.isPass());
        assertFalse(GateOutcome.FAIL.isPass());
    }

    @Test
    void aMandatoryFailureAndAMandatoryIncompleteBlockAndAWarningDoesNot() {
        assertTrue(GateOutcome.FAIL.blocks(true));
        assertTrue(GateOutcome.INCOMPLETE.blocks(true));
        assertFalse(GateOutcome.WARN.blocks(true));
        assertFalse(GateOutcome.PASS.blocks(true));
        for (final var outcome : GateOutcome.values()) {
            assertFalse(outcome.blocks(false), outcome + " of a check that is not mandatory");
        }
    }

    @Test
    void ofListCombinesAndNothingIsAPass() {
        assertEquals(GateOutcome.PASS, GateOutcome.of(List.of()));
        assertEquals(GateOutcome.INCOMPLETE, GateOutcome.of(List.of(GateOutcome.PASS, GateOutcome.INCOMPLETE, GateOutcome.WARN)));
        assertEquals(GateOutcome.FAIL, GateOutcome.of(List.of(GateOutcome.INCOMPLETE, GateOutcome.FAIL)));
    }

    @Test
    void severityOrdersFromInfoToCritical() {
        assertTrue(Severity.CRITICAL.atLeast(Severity.HIGH));
        assertTrue(Severity.HIGH.atLeast(Severity.HIGH));
        assertFalse(Severity.MEDIUM.atLeast(Severity.HIGH));
        assertTrue(Severity.LOW.atLeast(Severity.INFO));
    }
}
