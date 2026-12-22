package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.organization;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.project;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExemptionEvaluationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 22);

    @TempDir
    Path dir;

    private static SecurityFinding finding(final String component, final String cve) {
        return SecurityFinding.of("id-" + component, "osv", FindingCategory.VULNERABILITY, Severity.HIGH, Confidence.HIGH, "t", "d",
                Location.of("module.toml"), component, cve, "nabu.osv", List.of());
    }

    private static String exception(final SecurityFinding f, final String expires, final String scope, final String extra) {
        return "[[security.exceptions]]\nfingerprint = \"" + f.fingerprint() + "\"\nreason = \"accepted\"\nowner = \"team-a\"\nscope = \"" + scope
                + "\"\nexpires = " + expires + "\n" + extra;
    }

    @Test
    void anActiveExceptionMakesExactlyThatFindingExceptedAndNoOther() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var b = finding("com.example:other:1.0", "CVE-1");
        final var later = finding("com.example:lib:1.1", "CVE-1");
        final var policy = PolicyResolver.resolve(List.of(project(dir, exception(a, "2027-01-31", "project", ""))));
        final var result = ExemptionEvaluation.evaluate(policy, List.of(a, b, later), "module:core", TODAY);
        assertEquals(List.of(FindingStatus.EXCEPTED, FindingStatus.OPEN, FindingStatus.OPEN), result.findings().stream().map(SecurityFinding::status).toList());
        assertTrue(result.problems().isEmpty());
    }

    @Test
    void anExceptionOfOneModuleDoesNotCoverAnother() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var policy = PolicyResolver.resolve(List.of(project(dir, exception(a, "2027-01-31", "module:core", ""))));
        assertEquals(FindingStatus.EXCEPTED, ExemptionEvaluation.evaluate(policy, List.of(a), "module:core", TODAY).findings().get(0).status());
        assertEquals(FindingStatus.OPEN, ExemptionEvaluation.evaluate(policy, List.of(a), "module:api", TODAY).findings().get(0).status());
    }

    @Test
    void anExpiredExceptionIsNotAppliedAndIsReported() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var policy = PolicyResolver.resolve(List.of(project(dir, exception(a, "2026-12-21", "project", ""))));
        final var result = ExemptionEvaluation.evaluate(policy, List.of(a), "project", TODAY);
        assertEquals(FindingStatus.OPEN, result.findings().get(0).status());
        assertEquals(1, result.problems().size());
        assertEquals(ExemptionEvaluation.Kind.EXPIRED, result.problems().get(0).kind());
        assertTrue(result.problems().get(0).message().contains("expired on 2026-12-21"), result.problems().get(0).message());
        // the last day still counts
        final var lastDay = PolicyResolver.resolve(List.of(project(dir.resolve("x"), exception(a, "2026-12-22", "project", ""))));
        assertEquals(FindingStatus.EXCEPTED, ExemptionEvaluation.evaluate(lastDay, List.of(a), "project", TODAY).findings().get(0).status());
    }

    @Test
    void anExceptionThatLastsLongerThanThePolicyAllowsIsNotApplied() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var org = organization(dir.resolve("o"), "[security.exception-policy]\nmax-days = 30\n");
        final var project = project(dir.resolve("p"), exception(a, "2027-06-01", "project", ""));
        final var result = ExemptionEvaluation.evaluate(PolicyResolver.resolve(List.of(org, project)), List.of(a), "project", TODAY);
        assertEquals(FindingStatus.OPEN, result.findings().get(0).status());
        assertEquals(ExemptionEvaluation.Kind.TOO_LONG, result.problems().get(0).kind());
        assertTrue(result.problems().get(0).message().contains("30 days"), result.problems().get(0).message());
    }

    @Test
    void whenTheOrganizationNamesApproversTheExceptionNeedsOne() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var b = finding("com.example:b:1.0", "CVE-2");
        final var org = organization(dir.resolve("o"), "[security.exception-policy]\napprover-roles = [\"security-lead\"]\n");
        final var project = project(dir.resolve("p"), exception(a, "2027-01-31", "project", "approved-by = \"security-lead\"\n\n")
                + exception(b, "2027-01-31", "project", "approved-by = \"intern\"\n"));
        final var result = ExemptionEvaluation.evaluate(PolicyResolver.resolve(List.of(org, project)), List.of(a, b), "project", TODAY);
        assertEquals(FindingStatus.EXCEPTED, result.findings().get(0).status());
        assertEquals(FindingStatus.OPEN, result.findings().get(1).status());
        assertEquals(ExemptionEvaluation.Kind.NOT_APPROVED, result.problems().get(0).kind());
    }

    @Test
    void anExceptionThatMatchesNoFindingIsReportedAsUnused() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var policy = PolicyResolver.resolve(List.of(project(dir, exception(a, "2027-01-31", "project", ""))));
        final var result = ExemptionEvaluation.evaluate(policy, List.of(), "project", TODAY);
        assertEquals(ExemptionEvaluation.Kind.UNUSED, result.problems().get(0).kind());
    }

    @Test
    void anExceptionOfTheOrganizationAppliesToEveryProject() {
        final var a = finding("com.example:lib:1.0", "CVE-1");
        final var org = organization(dir.resolve("o"), exception(a, "2027-01-31", "project", ""));
        final var result = ExemptionEvaluation.evaluate(PolicyResolver.resolve(List.of(org)), List.of(a), "project", TODAY);
        assertEquals(FindingStatus.EXCEPTED, result.findings().get(0).status());
        assertTrue(PolicyResolver.resolve(List.of(org)).describe().contains("organization policy"));
    }
}
