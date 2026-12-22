package io.github.potjerodekool.nabu.security.report;

import io.github.potjerodekool.nabu.security.MiniJson;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.github.potjerodekool.nabu.security.MiniJson.array;
import static io.github.potjerodekool.nabu.security.MiniJson.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonReportTest {

    @Test
    void theReportIsValidJsonWithAllTheFields() {
        final var json = JsonReport.write(ReportFixtures.report(List.of()));
        final var root = object(MiniJson.parse(json));
        assertEquals("nabu-security-report/1", root.get("format"));
        assertEquals("nabu", object(root.get("tool")).get("name"));
        assertEquals("0.1.0", object(root.get("tool")).get("version"));
        assertEquals("2026-12-22T12:00:00Z", root.get("generatedAt"));
        assertEquals("FAIL", root.get("outcome"));
        assertEquals(List.of(), array(root.get("incomplete")));

        final var gate = object(array(root.get("gates")).get(0));
        assertEquals("BUILD", gate.get("phase"));
        assertEquals("FAIL", gate.get("outcome"));
        assertEquals(List.of("1 CRITICAL finding"), array(gate.get("reasons")));

        final var findings = array(root.get("findings"));
        assertEquals(3, findings.size());
        final var f1 = object(findings.get(0));
        assertEquals("f1", f1.get("id"));
        assertEquals("OSV-CVE-2026-0001", f1.get("ruleId"));
        assertEquals("VULNERABILITY", f1.get("category"));
        assertEquals("CRITICAL", f1.get("severity"));
        assertEquals("HIGH", f1.get("confidence"));
        assertEquals("OPEN", f1.get("status"));
        assertEquals("com.example:lib:1.0", f1.get("componentId"));
        assertEquals("CVE-2026-0001", f1.get("vulnerabilityId"));
        assertEquals("nabu.osv", f1.get("sourceTool"));
        assertEquals(64, ((String) f1.get("fingerprint")).length());
        assertEquals(List.of("https://example.org/CVE-2026-0001"), array(f1.get("references")));
        assertEquals("module.toml", object(f1.get("location")).get("path"));
        assertEquals(12L, object(f1.get("location")).get("line"));
    }

    @Test
    void textWithQuotesNewLinesAndControlCharactersComesBackAsItWas() {
        final var root = object(MiniJson.parse(JsonReport.write(ReportFixtures.report(List.of()))));
        final var f1 = object(array(root.get("findings")).get(0));
        assertEquals("A \"quoted\" text\nwith a new line and a tab\t and a backslash \\ and \u0001", f1.get("description"));
    }

    @Test
    void aFindingWithoutALocationOrALineHasNoSuchFields() {
        final var root = object(MiniJson.parse(JsonReport.write(ReportFixtures.report(List.of()))));
        final var f2 = object(array(root.get("findings")).get(1));
        assertFalse(f2.containsKey("location"));
        assertNull(f2.get("remediation"));
        final var f3 = object(array(root.get("findings")).get(2));
        assertEquals("src/Config.java", object(f3.get("location")).get("path"));
        assertFalse(object(f3.get("location")).containsKey("line"));
    }

    @Test
    void whatIsIncompleteIsInTheReportAndTheOutcomeIsNotAPass() {
        final var report = new io.github.potjerodekool.nabu.security.SecurityReport("nabu", "0.1.0", ReportFixtures.NOW, List.of(), List.of(),
                List.of("gitleaks is not installed"));
        final var root = object(MiniJson.parse(JsonReport.write(report)));
        assertEquals("INCOMPLETE", root.get("outcome"));
        assertEquals(List.of("gitleaks is not installed"), array(root.get("incomplete")));
        assertTrue(array(root.get("findings")).isEmpty());
        assertTrue(array(root.get("gates")).isEmpty());
    }

    @Test
    void theOutputIsTheSameEveryTime() {
        assertEquals(JsonReport.write(ReportFixtures.report(List.of())), JsonReport.write(ReportFixtures.report(List.of())));
    }

    @Test
    void theDataThatTheResultRestsOnIsInTheReport() {
        final var report = new io.github.potjerodekool.nabu.security.SecurityReport("nabu", "1", java.time.Instant.parse("2026-12-22T10:00:00Z"),
                List.of(), List.of(), List.of(), java.util.Map.of("vulnerability-data.age-days", "3"));
        final var root = object(io.github.potjerodekool.nabu.security.MiniJson.parse(JsonReport.write(report)));
        assertEquals("3", object(root.get("data")).get("vulnerability-data.age-days"));
        final var sarif = object(io.github.potjerodekool.nabu.security.MiniJson.parse(SarifReport.write(report)));
        assertEquals("3", object(object(object(array(sarif.get("runs")).get(0)).get("properties")).get("nabuData")).get("vulnerability-data.age-days"));
    }
}
