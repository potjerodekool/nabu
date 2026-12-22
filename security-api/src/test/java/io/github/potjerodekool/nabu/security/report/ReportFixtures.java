package io.github.potjerodekool.nabu.security.report;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.GateOutcome;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.GateResult;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.SecurityReport;
import io.github.potjerodekool.nabu.security.Severity;

import java.time.Instant;
import java.util.List;

final class ReportFixtures {

    static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

    private ReportFixtures() {
    }

    static List<SecurityFinding> findings() {
        return List.of(
                SecurityFinding.of("f1", "OSV-CVE-2026-0001", FindingCategory.VULNERABILITY, Severity.CRITICAL, Confidence.HIGH,
                        "Remote code execution in lib", "A \"quoted\" text\nwith a new line and a tab\t and a backslash \\ and \u0001",
                        new Location("module.toml", 12), "com.example:lib:1.0", "CVE-2026-0001", "nabu.osv",
                        List.of("https://example.org/CVE-2026-0001")),
                SecurityFinding.of("f2", "OSV-CVE-2026-0001", FindingCategory.VULNERABILITY, Severity.MEDIUM, Confidence.MEDIUM,
                        "Remote code execution in lib", "", null, "com.example:other:2.0", "CVE-2026-0001", "nabu.osv", List.of()),
                SecurityFinding.of("f3", "secret.aws-key", FindingCategory.SECRET, Severity.LOW, Confidence.LOW,
                        "A key", "found in a file", Location.of("src/Config.java"), null, null, "gitleaks", List.of()));
    }

    static SecurityReport report(final List<String> incomplete) {
        return new SecurityReport("nabu", "0.1.0", NOW, findings(),
                List.of(new GateResult(GatePhase.BUILD, GateOutcome.FAIL, List.of("1 CRITICAL finding"))), incomplete);
    }
}
