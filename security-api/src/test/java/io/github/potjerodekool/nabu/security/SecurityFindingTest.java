package io.github.potjerodekool.nabu.security;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityFindingTest {

    private static SecurityFinding finding(final Location location, final Severity severity, final String title) {
        return SecurityFinding.of("f1", "CVE-RULE", FindingCategory.VULNERABILITY, severity, Confidence.HIGH, title,
                "text", location, "com.example:lib:1.0", "CVE-2026-0001", "nabu.osv", List.of("https://example.org/a"));
    }

    @Test
    void theFingerprintIsTheSameForTheSameFindingAndDiffersForAnother() {
        final var a = finding(new Location("pom.xml", 10), Severity.HIGH, "A");
        final var b = finding(new Location("pom.xml", 10), Severity.HIGH, "A");
        assertEquals(a.fingerprint(), b.fingerprint());
        assertEquals(64, a.fingerprint().length());

        final var otherVulnerability = SecurityFinding.of("f1", "CVE-RULE", FindingCategory.VULNERABILITY, Severity.HIGH,
                Confidence.HIGH, "A", "text", new Location("pom.xml", 10), "com.example:lib:1.0", "CVE-2026-0002", "nabu.osv", List.of());
        assertNotEquals(a.fingerprint(), otherVulnerability.fingerprint());
        final var otherComponent = SecurityFinding.of("f1", "CVE-RULE", FindingCategory.VULNERABILITY, Severity.HIGH,
                Confidence.HIGH, "A", "text", new Location("pom.xml", 10), "com.example:lib:1.1", "CVE-2026-0001", "nabu.osv", List.of());
        assertNotEquals(a.fingerprint(), otherComponent.fingerprint());
        final var otherPath = finding(new Location("other/pom.xml", 10), Severity.HIGH, "A");
        assertNotEquals(a.fingerprint(), otherPath.fingerprint());
    }

    @Test
    void theFingerprintDoesNotChangeWhenTheLineTheTitleOrTheSeverityChange() {
        final var a = finding(new Location("pom.xml", 10), Severity.HIGH, "A");
        final var moved = finding(new Location("pom.xml", 99), Severity.CRITICAL, "Another title");
        assertEquals(a.fingerprint(), moved.fingerprint());
    }

    @Test
    void theFieldsOfTheFingerprintDoNotRunTogether() {
        final var a = SecurityFinding.of("f", "ab", FindingCategory.CODE, Severity.LOW, Confidence.LOW, "t", null, null, "c", null, "tool", null);
        final var b = SecurityFinding.of("f", "a", FindingCategory.CODE, Severity.LOW, Confidence.LOW, "t", null, null, "bc", null, "tool", null);
        assertNotEquals(a.fingerprint(), b.fingerprint());
    }

    @Test
    void aFindingIsOpenWhenItIsMadeAndCanChangeStatus() {
        final var a = finding(Location.of("pom.xml"), Severity.LOW, "A");
        assertEquals(FindingStatus.OPEN, a.status());
        final var excepted = a.withStatus(FindingStatus.EXCEPTED);
        assertEquals(FindingStatus.EXCEPTED, excepted.status());
        assertEquals(a.fingerprint(), excepted.fingerprint());
        assertEquals(FindingStatus.OPEN, a.status());
    }

    @Test
    void requiredFieldsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> SecurityFinding.of(null, "r", FindingCategory.CODE, Severity.LOW,
                Confidence.LOW, "t", null, null, null, null, "tool", null));
        assertThrows(IllegalArgumentException.class, () -> SecurityFinding.of("i", "r", FindingCategory.CODE, null,
                Confidence.LOW, "t", null, null, null, null, "tool", null));
        assertThrows(IllegalArgumentException.class, () -> SecurityFinding.of("i", "r", FindingCategory.CODE, Severity.LOW,
                Confidence.LOW, null, null, null, null, null, "tool", null));
        assertThrows(IllegalArgumentException.class, () -> new Location(null, 1));
        assertThrows(IllegalArgumentException.class, () -> new Location("a", -1));
    }

    @Test
    void theListOfReferencesIsACopy() {
        final var refs = new ArrayList<>(List.of("a"));
        final var f = finding(Location.of("x"), Severity.LOW, "t");
        final var g = SecurityFinding.of("i", "r", FindingCategory.CODE, Severity.LOW, Confidence.LOW, "t", null, null, null, null, "tool", refs);
        refs.add("b");
        assertEquals(List.of("a"), g.references());
        assertThrows(UnsupportedOperationException.class, () -> f.references().add("x"));
        assertEquals("", g.description());
    }

    @Test
    void aLocationPrintsWithTheLineWhenThereIsOne() {
        assertEquals("pom.xml:10", new Location("pom.xml", 10).toString());
        assertEquals("pom.xml", Location.of("pom.xml").toString());
        assertTrue(new Location("a", 1).hasLine());
    }

    @Test
    void anAnalysisThatCouldNotRunIsNotComplete() {
        assertTrue(AnalysisResult.complete(List.of()).isComplete());
        final var r = AnalysisResult.incomplete("gitleaks is not installed");
        assertEquals(List.of("gitleaks is not installed"), r.incomplete());
        assertEquals(false, r.isComplete());
    }

    @Test
    void aReportWithNothingIncompleteAndNoGateIsAPassAndAnIncompleteOneIsNot() {
        final var now = java.time.Instant.parse("2026-12-22T12:00:00Z");
        assertEquals(GateOutcome.PASS, new SecurityReport("nabu", "1", now, null, null, null).outcome());
        assertEquals(GateOutcome.INCOMPLETE, new SecurityReport("nabu", "1", now, null, null, List.of("x")).outcome());
        final var gates = List.of(new GateResult(GatePhase.BUILD, GateOutcome.WARN, List.of("w")));
        assertEquals(GateOutcome.WARN, new SecurityReport("nabu", "1", now, null, gates, null).outcome());
        assertEquals(GateOutcome.INCOMPLETE, new SecurityReport("nabu", "1", now, null, gates, List.of("x")).outcome());
    }
}
