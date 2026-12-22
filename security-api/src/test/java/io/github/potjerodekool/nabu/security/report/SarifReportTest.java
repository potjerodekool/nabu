package io.github.potjerodekool.nabu.security.report;

import io.github.potjerodekool.nabu.security.MiniJson;
import io.github.potjerodekool.nabu.security.Severity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static io.github.potjerodekool.nabu.security.MiniJson.array;
import static io.github.potjerodekool.nabu.security.MiniJson.object;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A check of the structure that SARIF 2.1.0 requires (the version, the schema, a run with a tool driver with a name, results with a message
 * and valid levels, rule indexes that point at their rule, regions that start at line 1 or later). The JSON schema itself is not in the
 * tests: the module has no JSON schema library.
 */
class SarifReportTest {

    private static final Set<String> LEVELS = Set.of("none", "note", "warning", "error");

    @Test
    void theReportHasWhatSarifRequires() {
        final var root = object(MiniJson.parse(SarifReport.write(ReportFixtures.report(List.of()))));
        assertEquals("2.1.0", root.get("version"));
        assertEquals("https://json.schemastore.org/sarif-2.1.0.json", root.get("$schema"));
        final var runs = array(root.get("runs"));
        assertEquals(1, runs.size());
        final var run = object(runs.get(0));
        final var driver = object(object(run.get("tool")).get("driver"));
        assertEquals("nabu", driver.get("name"));
        assertEquals("0.1.0", driver.get("version"));
        final var rules = array(driver.get("rules"));
        assertEquals(2, rules.size(), "one rule per rule id, not per finding");
        assertEquals("OSV-CVE-2026-0001", object(rules.get(0)).get("id"));
        assertEquals("secret.aws-key", object(rules.get(1)).get("id"));

        final var results = array(run.get("results"));
        assertEquals(3, results.size());
        for (final var r : results) {
            final var result = object(r);
            assertTrue(LEVELS.contains(result.get("level")), "level " + result.get("level"));
            assertFalse(((String) object(result.get("message")).get("text")).isEmpty());
            final int ruleIndex = ((Long) result.get("ruleIndex")).intValue();
            assertEquals(object(rules.get(ruleIndex)).get("id"), result.get("ruleId"));
            for (final var l : result.containsKey("locations") ? array(result.get("locations")) : List.of()) {
                final var physical = object(object(l).get("physicalLocation"));
                assertFalse(((String) object(physical.get("artifactLocation")).get("uri")).isEmpty());
                if (physical.containsKey("region")) {
                    assertTrue((Long) object(physical.get("region")).get("startLine") >= 1);
                }
            }
        }
    }

    @Test
    void theSeverityBecomesTheLevelAndTheSecuritySeverityAndTheFingerprintIsKept() {
        final var root = object(MiniJson.parse(SarifReport.write(ReportFixtures.report(List.of()))));
        final var results = array(object(array(root.get("runs")).get(0)).get("results"));
        final var critical = object(results.get(0));
        assertEquals("error", critical.get("level"));
        assertEquals("9.5", object(critical.get("properties")).get("security-severity"));
        assertEquals(64, ((String) object(critical.get("partialFingerprints")).get("nabuFingerprint/v1")).length());
        assertEquals("warning", object(results.get(1)).get("level"));
        assertEquals("note", object(results.get(2)).get("level"));
        assertEquals(12L, object(object(object(array(critical.get("locations")).get(0)).get("physicalLocation")).get("region")).get("startLine"));
        assertFalse(object(results.get(1)).containsKey("locations"), "no location, no locations");
    }

    @Test
    void everySeverityHasALevelAndANumber() {
        for (final var severity : Severity.values()) {
            assertTrue(LEVELS.contains(SarifReport.level(severity)));
            assertTrue(Double.parseDouble(SarifReport.securitySeverity(severity)) >= 0.0);
        }
    }

    @Test
    void aRunThatIsIncompleteIsNotSuccessfulAndSaysWhy() {
        final var root = object(MiniJson.parse(SarifReport.write(ReportFixtures.report(List.of("the vulnerability data is 40 days old")))));
        final var invocation = object(array(object(array(root.get("runs")).get(0)).get("invocations")).get(0));
        assertEquals(Boolean.FALSE, invocation.get("executionSuccessful"));
        final var notification = object(array(invocation.get("toolExecutionNotifications")).get(0));
        assertEquals("error", notification.get("level"));
        assertEquals("the vulnerability data is 40 days old", object(notification.get("message")).get("text"));
    }

    @Test
    void aCompleteRunIsSuccessful() {
        final var root = object(MiniJson.parse(SarifReport.write(ReportFixtures.report(List.of()))));
        final var invocation = object(array(object(array(root.get("runs")).get(0)).get("invocations")).get(0));
        assertEquals(Boolean.TRUE, invocation.get("executionSuccessful"));
        assertTrue(array(invocation.get("toolExecutionNotifications")).isEmpty());
    }
}
