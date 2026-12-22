package io.github.potjerodekool.nabu.security.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyFilesTest {

    @TempDir
    Path dir;

    @Test
    void theLayersAreFoundAndPutTogether() {
        final var home = dir.resolve("home");
        final var project = dir.resolve("project");
        write(home, "org-policy.toml", "[security]\nformat = 1\nprofile = \"standard\"\n");
        write(project, "project.toml", "[security]\nprofile = \"strict\"\n");
        write(home, "security.toml", "[security]\nformat = 1\n[security.analysis]\nsast = true\n");
        final var policy = PolicyFiles.load(project, home, Map.of());
        assertEquals(Profile.STRICT, policy.profile());
        assertTrue(policy.enabled("sast"));
        assertEquals(project.resolve("project.toml"), policy.origin("profile").file());
        assertEquals(home.resolve("security.toml"), policy.origin("analysis.sast").file());
    }

    @Test
    void theEnvironmentNamesTheOrganizationFileAndAMissingOneIsAnError() {
        final var org = write(dir, "elsewhere/policy.toml", "[security]\nformat = 1\nprofile = \"strict\"\n");
        final var policy = PolicyFiles.load(dir.resolve("project"), dir.resolve("home"), Map.of("NABU_SECURITY_POLICY", org.toString()));
        assertEquals(Profile.STRICT, policy.profile());
        assertThrows(PolicyException.class, () -> PolicyFiles.load(dir.resolve("project"), dir.resolve("home"),
                Map.of("NABU_SECURITY_POLICY", dir.resolve("missing.toml").toString())));
    }

    @Test
    void withNoFilesAtAllTheDefaultsApply() {
        final var policy = PolicyFiles.load(dir.resolve("project"), dir.resolve("home"), Map.of());
        assertEquals(Profile.STANDARD, policy.profile());
    }

    @Test
    void aProjectWithoutASecurityTableIsNoLayer() {
        write(dir.resolve("project"), "project.toml", "[java]\nmin = 21\n");
        assertTrue(PolicyFiles.layers(dir.resolve("project"), dir.resolve("home"), Map.of()).isEmpty());
    }
}
