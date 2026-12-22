package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.developer;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.organization;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.project;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyResolverTest {

    @TempDir
    Path dir;

    @Test
    void withoutFilesTheDefaultsApplyAndSayWhere() {
        final var policy = PolicyResolver.resolve(List.of());
        assertEquals(Profile.STANDARD, policy.profile());
        assertTrue(policy.enabled("secrets"));
        assertFalse(policy.enabled("sast"));
        assertEquals(Set.of(Severity.CRITICAL, Severity.HIGH), policy.blockOn(GatePhase.BUILD));
        assertTrue(policy.mandatory(GatePhase.BUILD));
        assertFalse(policy.mandatory(GatePhase.DEVELOPMENT));
        assertEquals(7, policy.maxVulnerabilityDataAgeDays());
        assertEquals(90, policy.maxExceptionDays());
        assertEquals("Nabu defaults", policy.origin("profile").toString());
    }

    @Test
    void theProjectCanChangeADefaultEvenToSomethingWeaker() {
        final var policy = PolicyResolver.resolve(List.of(project(dir, "profile = \"basic\"\n[security.analysis]\nsecrets = false\n")));
        assertEquals(Profile.BASIC, policy.profile());
        assertFalse(policy.enabled("secrets"));
        assertEquals(dir.resolve("project.toml"), policy.origin("profile").file());
    }

    @Test
    void aProjectCanAddRequirementsToTheOrganizationsMinimum() {
        final var policy = PolicyResolver.resolve(List.of(
                organization(dir, "profile = \"standard\"\n[security.analysis]\nsast = true\n[security.gates.build]\nblock-on = [\"CRITICAL\", \"HIGH\"]\n"),
                project(dir, "profile = \"strict\"\n[security.analysis]\nsast = true\nlicense-scan = true\n[security.gates.build]\nblock-on = [\"CRITICAL\", \"HIGH\", \"MEDIUM\"]\n")));
        assertEquals(Profile.STRICT, policy.profile());
        assertTrue(policy.enabled("sast"));
        assertTrue(policy.enabled("license-scan"));
        assertEquals(Set.of(Severity.CRITICAL, Severity.HIGH, Severity.MEDIUM), policy.blockOn(GatePhase.BUILD));
    }

    @Test
    void aProjectCannotRelaxWhatTheOrganizationSetAndTheErrorNamesBothFiles() {
        final var org = organization(dir.resolve("org"), "[security.analysis]\nsecrets = true\n");
        final var project = project(dir.resolve("proj"), "[security.analysis]\nsecrets = false\n");
        final var e = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project)));
        assertTrue(e.getMessage().contains("security.analysis.secrets = false"), e.getMessage());
        assertTrue(e.getMessage().contains("weaker than true"), e.getMessage());
        assertTrue(e.getMessage().contains(dir.resolve("org").resolve("org-policy.toml").toString()), e.getMessage());
        assertTrue(e.getMessage().contains(dir.resolve("proj").resolve("project.toml").toString()), e.getMessage());
        assertTrue(e.getMessage().contains("line 6"), "the line in the project file: " + e.getMessage());
    }

    @Test
    void everyKindOfSettingCanNotBeRelaxed() {
        record Case(String org, String project, String what) {
        }
        final var cases = List.of(
                new Case("profile = \"strict\"\n", "profile = \"standard\"\n", "profile"),
                new Case("[security.gates.build]\nblock-on = [\"CRITICAL\", \"HIGH\"]\n", "[security.gates.build]\nblock-on = [\"CRITICAL\"]\n", "block-on"),
                new Case("[security.gates.build]\nmandatory = true\n", "[security.gates.build]\nmandatory = false\n", "mandatory"),
                new Case("[security.gates.release]\nrequire-sbom = true\n", "[security.gates.release]\nrequire-sbom = false\n", "require-sbom"),
                new Case("[security.vulnerability-data]\nmax-age-days = 3\n", "[security.vulnerability-data]\nmax-age-days = 30\n", "max-age-days"),
                new Case("[security.exception-policy]\nmax-days = 30\n", "[security.exception-policy]\nmax-days = 90\n", "max-days"),
                new Case("[security.exception-policy]\napprover-roles = [\"security-lead\"]\n",
                        "[security.exception-policy]\napprover-roles = [\"security-lead\", \"developer\"]\n", "approver-roles"),
                new Case("[security.exception-policy]\napprover-roles = [\"security-lead\"]\n",
                        "[security.exception-policy]\napprover-roles = []\n", "approver-roles empty"));
        for (final var c : cases) {
            final var sub = dir.resolve(c.what().replace(' ', '_'));
            final var org = organization(sub.resolve("o"), c.org());
            final var project = project(sub.resolve("p"), c.project());
            assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project)), c.what());
        }
    }

    @Test
    void theStricterValueOfEveryKindIsAccepted() {
        final var org = organization(dir.resolve("o"), "[security.vulnerability-data]\nmax-age-days = 7\n[security.exception-policy]\nmax-days = 90\n"
                + "approver-roles = [\"security-lead\", \"cto\"]\n");
        final var project = project(dir.resolve("p"), "[security.vulnerability-data]\nmax-age-days = 2\n[security.exception-policy]\nmax-days = 30\n"
                + "approver-roles = [\"security-lead\"]\n");
        final var policy = PolicyResolver.resolve(List.of(org, project));
        assertEquals(2, policy.maxVulnerabilityDataAgeDays());
        assertEquals(30, policy.maxExceptionDays());
        assertEquals(Set.of("security-lead"), policy.approverRoles());
    }

    @Test
    void aRevocationOfKeysIsAddedToByALowerLayerAndNeverTakenAway() {
        final var org = organization(dir.resolve("o"), "[security.signing]\nrevoked-keys = [\"aaaaaaaaaaaaaaaa\"]\n");
        final var more = project(dir.resolve("p"), "[security.signing]\nrevoked-keys = [\"aaaaaaaaaaaaaaaa\", \"bbbbbbbbbbbbbbbb\"]\n");
        assertEquals(Set.of("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb"), PolicyResolver.resolve(List.of(org, more)).revokedKeys());
        final var fewer = project(dir.resolve("q"), "[security.signing]\nrevoked-keys = [\"bbbbbbbbbbbbbbbb\"]\n");
        final var e = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, fewer)));
        assertTrue(e.getMessage().contains("security.signing.revoked-keys"), e.getMessage());
        final var none = project(dir.resolve("r"), "profile = \"strict\"\n");
        assertEquals(Set.of("aaaaaaaaaaaaaaaa"), PolicyResolver.resolve(List.of(org, none)).revokedKeys());
    }

    @Test
    void theDeveloperIsHeldToTheProjectToo() {
        final var project = project(dir.resolve("p"), "profile = \"strict\"\n");
        final var developer = developer(dir.resolve("d"), "profile = \"basic\"\n");
        final var e = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(project, developer)));
        assertTrue(e.getMessage().contains("weaker than strict"), e.getMessage());
        final var stricter = developer(dir.resolve("d2"), "[security.analysis]\nsast = true\n");
        assertTrue(PolicyResolver.resolve(List.of(project, stricter)).enabled("sast"));
    }

    @Test
    void theOrganizationFloorHoldsForTheDeveloperEvenWhenTheProjectDidNotSetIt() {
        final var org = organization(dir.resolve("o"), "[security.analysis]\nsecrets = true\n");
        final var project = project(dir.resolve("p"), "profile = \"strict\"\n");
        final var developer = developer(dir.resolve("d"), "[security.analysis]\nsecrets = false\n");
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project, developer)));
    }

    @Test
    void theDeveloperMayNotHaveExceptions() {
        final var developer = developer(dir, "[[security.exceptions]]\nfingerprint = \"" + "a".repeat(64) + "\"\nreason = \"r\"\nowner = \"o\"\n"
                + "scope = \"project\"\nexpires = 2027-01-01\n");
        final var e = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(developer)));
        assertTrue(e.getMessage().contains("may not have exceptions"), e.getMessage());
    }

    @Test
    void theLayersMustComeInOrder() {
        final var project = project(dir.resolve("p"), "profile = \"strict\"\n");
        final var org = organization(dir.resolve("o"), "profile = \"standard\"\n");
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(project, org)));
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, org)));
    }

    @Test
    void theEffectiveViewShowsTheOriginOfEverySettingWithTheLine() {
        final var org = organization(dir.resolve("o"), "profile = \"standard\"\n");
        final var project = project(dir.resolve("p"), "[security.gates.build]\nblock-on = [\"CRITICAL\", \"HIGH\", \"MEDIUM\"]\n");
        final var policy = PolicyResolver.resolve(List.of(org, project));
        final var text = policy.describe();
        assertTrue(text.contains("profile = standard"), text);
        assertTrue(text.contains("# organization policy (" + dir.resolve("o").resolve("org-policy.toml") + ":3)"), text);
        assertTrue(text.contains("gates.build.block-on = [CRITICAL, HIGH, MEDIUM]"), text);
        assertTrue(text.contains("# project policy (" + dir.resolve("p").resolve("project.toml") + ":6)"), text);
        assertTrue(text.contains("analysis.sast = false") && text.contains("# Nabu defaults"), text);
        for (final var key : policy.keys()) {
            assertTrue(policy.origin(key) != null, key);
        }
    }
}
