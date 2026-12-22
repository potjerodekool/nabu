package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.GateOutcome;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.PolicyLayer;
import io.github.potjerodekool.nabu.security.policy.PolicyParser;
import io.github.potjerodekool.nabu.security.policy.PolicyResolver;
import io.github.potjerodekool.nabu.security.policy.LayerKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GateEngineTest {

    @TempDir
    Path dir;

    private EffectivePolicy policy(final String body) throws Exception {
        final var file = dir.resolve("project.toml");
        Files.writeString(file, "[java]\nmin = 21\n\n[security]\n" + body);
        return PolicyResolver.resolve(List.of(PolicyParser.parse(LayerKind.PROJECT, file, false)));
    }

    private static SecurityFinding finding(final Severity severity, final String id, final FindingStatus status) {
        return SecurityFinding.of("f", "osv-advisory", FindingCategory.VULNERABILITY, severity, Confidence.HIGH, "t", "", null,
                "pkg:maven/g/a@1", id, "nabu-osv", List.of()).withStatus(status);
    }

    @Test
    void noFindingsAndNothingIncompleteIsAPass() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(), List.of(), List.of(), List.of());
        assertEquals(GateOutcome.PASS, j.gate().outcome());
        assertFalse(j.blocks());
    }

    @Test
    void anOpenFindingOfABlockingSeverityFailsAndBlocksTheMandatoryBuildGate() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(finding(Severity.HIGH, "CVE-1", FindingStatus.OPEN)), List.of(), List.of(), List.of());
        assertEquals(GateOutcome.FAIL, j.gate().outcome());
        assertTrue(j.blocks());
        assertTrue(j.gate().reasons().get(0).startsWith("FAIL: HIGH CVE-1 in pkg:maven/g/a@1 ["), j.gate().reasons().get(0));
    }

    @Test
    void aSeverityThatIsNotInBlockOnIsAWarning() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(finding(Severity.MEDIUM, "CVE-2", FindingStatus.OPEN)), List.of(), List.of(), List.of());
        assertEquals(GateOutcome.WARN, j.gate().outcome());
        assertFalse(j.blocks());
        assertTrue(j.gate().reasons().get(0).contains("MEDIUM is not in gates.build.block-on"));
    }

    @Test
    void theBlockOnSetOfThePolicyIsUsed() throws Exception {
        final var j = GateEngine.judge(policy("[security.gates.build]\nblock-on = [\"CRITICAL\", \"HIGH\", \"MEDIUM\"]\n"), GatePhase.BUILD,
                List.of(finding(Severity.MEDIUM, "CVE-2", FindingStatus.OPEN)), List.of(), List.of(), List.of());
        assertEquals(GateOutcome.FAIL, j.gate().outcome());
    }

    @Test
    void anExceptedFindingIsAWarningWhateverItsSeverity() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(finding(Severity.CRITICAL, "CVE-3", FindingStatus.EXCEPTED)), List.of(), List.of(), List.of());
        assertEquals(GateOutcome.WARN, j.gate().outcome());
        assertFalse(j.blocks());
        assertTrue(j.gate().reasons().get(0).startsWith("accepted: CRITICAL CVE-3"));
    }

    @Test
    void incompleteIsNotAPassAndBlocksAMandatoryGate() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(), List.of("there is no vulnerability data"), List.of(), List.of());
        assertEquals(GateOutcome.INCOMPLETE, j.gate().outcome());
        assertTrue(j.blocks());
        assertEquals("INCOMPLETE: there is no vulnerability data", j.gate().reasons().get(0));
    }

    @Test
    void aFailBeatsIncompleteAndBothAreInTheReasons() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(finding(Severity.CRITICAL, "CVE-4", FindingStatus.OPEN)),
                List.of("data too old"), List.of(), List.of());
        assertEquals(GateOutcome.FAIL, j.gate().outcome());
        assertEquals(2, j.gate().reasons().size());
    }

    @Test
    void aGateThatIsNotMandatoryDoesNotBlockWhateverTheOutcome() throws Exception {
        final var p = policy("[security.gates.build]\nmandatory = false\n");
        assertFalse(GateEngine.judge(p, GatePhase.BUILD, List.of(finding(Severity.CRITICAL, "CVE-5", FindingStatus.OPEN)), List.of("x"), List.of(), List.of()).blocks());
    }

    @Test
    void theDevelopmentGateIsNotMandatoryByDefaultAndOnlyBlocksCritical() throws Exception {
        final var p = policy("");
        assertFalse(GateEngine.judge(p, GatePhase.DEVELOPMENT, List.of(finding(Severity.CRITICAL, "CVE-6", FindingStatus.OPEN)), List.of(), List.of(), List.of()).blocks());
        assertEquals(GateOutcome.WARN, GateEngine.judge(p, GatePhase.DEVELOPMENT, List.of(finding(Severity.HIGH, "CVE-7", FindingStatus.OPEN)), List.of(), List.of(), List.of()).gate().outcome());
    }

    @Test
    void notesAreInTheReasonsAndDoNotChangeThePass() throws Exception {
        final var j = GateEngine.judge(policy(""), GatePhase.BUILD, List.of(), List.of(), List.of(), List.of("the check is off"));
        assertEquals(GateOutcome.PASS, j.gate().outcome());
        assertEquals(List.of("the check is off"), j.gate().reasons());
    }
}
