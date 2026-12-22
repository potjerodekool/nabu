package io.github.potjerodekool.nabu.security.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyParserTest {

    @TempDir
    Path dir;

    private String error(final LayerKind kind, final boolean standalone, final String text) {
        final var file = write(dir, "f" + Math.abs(text.hashCode()) + "/x.toml", text);
        return assertThrows(PolicyException.class, () -> PolicyParser.parse(kind, file, standalone)).getMessage();
    }

    @Test
    void projectTomlIsReadForItsSecurityTableAndTheOtherTablesAreLeftAlone() {
        final var file = write(dir, "project.toml", "[workspace]\nmembers = [\"a\"]\n\n[security]\nprofile = \"strict\"\n\n[security.analysis]\nsast = true\n");
        final var layer = PolicyParser.parse(LayerKind.PROJECT, file, false);
        assertEquals(Map.of("profile", Profile.STRICT, "analysis.sast", true), layer.values());
        assertEquals(5, layer.lines().get("profile"));
        assertEquals(8, layer.lines().get("analysis.sast"));
    }

    @Test
    void aFileWithoutASecurityTableIsAnEmptyLayer() {
        final var file = write(dir, "project.toml", "[java]\nmin = 21\n");
        assertTrue(PolicyParser.parse(LayerKind.PROJECT, file, false).values().isEmpty());
    }

    @Test
    void anUnknownKeyIsAnErrorWithTheFileTheKeyAndTheLine() {
        final var message = error(LayerKind.PROJECT, false, "[security]\nprofile = \"strict\"\n[security.analysis]\nsatst = true\n");
        assertTrue(message.contains("line 4"), message);
        assertTrue(message.contains("unknown key security.analysis.satst"), message);
        assertTrue(message.contains("x.toml"), message);
        assertTrue(error(LayerKind.PROJECT, false, "[security.gates.nowhere]\nblock-on = []\n").contains("unknown key"));
        assertTrue(error(LayerKind.PROJECT, false, "[security]\nprofil = \"strict\"\n").contains("unknown key security.profil"));
    }

    @Test
    void aValueOfTheWrongTypeIsAnError() {
        assertTrue(error(LayerKind.PROJECT, false, "[security]\nprofile = \"paranoid\"\n").contains("must be one of basic, standard, strict"));
        assertTrue(error(LayerKind.PROJECT, false, "[security.analysis]\nsast = \"yes\"\n").contains("must be true or false"));
        assertTrue(error(LayerKind.PROJECT, false, "[security.gates.build]\nblock-on = [\"SEVERE\"]\n").contains("not a severity"));
        assertTrue(error(LayerKind.PROJECT, false, "[security.vulnerability-data]\nmax-age-days = 0\n").contains("from 1 to 36500"));
        assertTrue(error(LayerKind.PROJECT, false, "[security.vulnerability-data]\nmax-age-days = 2.5\n").contains("from 1 to 36500"));
        assertTrue(error(LayerKind.PROJECT, false, "[security]\nformat = 1\nprofile = 3\n").contains("must be one of"));
    }

    @Test
    void severitiesAreReadInAnyCaseAndKeptAsASet() {
        final var file = write(dir, "project.toml", "[security.gates.build]\nblock-on = [\"high\", \"Critical\", \"high\"]\n");
        assertEquals(java.util.Set.of(io.github.potjerodekool.nabu.security.Severity.HIGH, io.github.potjerodekool.nabu.security.Severity.CRITICAL),
                PolicyParser.parse(LayerKind.PROJECT, file, false).values().get("gates.build.block-on"));
    }

    @Test
    void aLiteralSecretIsRefusedAndAReferenceIsAccepted() {
        final var message = error(LayerKind.PROJECT, false, "[security.credentials]\nnvd-api-key = \"12345-abcde-67890\"\n");
        assertTrue(message.contains("reference to the secret"), message);
        assertTrue(message.contains("line 2"), message);
        assertTrue(!message.contains("12345-abcde"), "the value is not repeated in the message: " + message);
        final var file = write(dir, "ok/project.toml", "[security.credentials]\nnvd-api-key = \"env:NVD_API_KEY\"\nsigning = \"keychain:nabu/signing\"\n");
        final var values = PolicyParser.parse(LayerKind.PROJECT, file, false).values();
        assertEquals("env:NVD_API_KEY", values.get("credentials.nvd-api-key"));
        assertEquals("keychain:nabu/signing", values.get("credentials.signing"));
    }

    @Test
    void theFormatIsRequiredInAStandaloneFileAndOnlyVersionOneIsRead() {
        assertTrue(error(LayerKind.ORGANIZATION, true, "[security]\nprofile = \"strict\"\n").contains("security.format is required"));
        assertTrue(error(LayerKind.ORGANIZATION, true, "[security]\nformat = 2\n").contains("format 1 only"));
        assertTrue(error(LayerKind.ORGANIZATION, true, "[security]\nformat = 1\n[other]\nx = 1\n").contains("unknown table other"));
        final var file = write(dir, "okfile/org.toml", "[security]\nformat = 1\nprofile = \"strict\"\n");
        assertEquals(Profile.STRICT, PolicyParser.parse(LayerKind.ORGANIZATION, file, true).values().get("profile"));
    }

    @Test
    void aFileThatIsNotTomlOrNotThereIsAnError() {
        assertTrue(error(LayerKind.PROJECT, false, "[security\nprofile = ").contains("not valid TOML"));
        assertTrue(assertThrows(PolicyException.class, () -> PolicyParser.parse(LayerKind.PROJECT, dir.resolve("nothing.toml"), false))
                .getMessage().contains("does not exist"));
    }

    @Test
    void exceptionsAreReadWithTheirFieldsAndLines() {
        final var fp = "ab".repeat(32);
        final var file = write(dir, "project.toml", "[security]\nprofile = \"strict\"\n\n[[security.exceptions]]\nfingerprint = \"" + fp + "\"\nreason = \"not reachable\"\n"
                + "owner = \"team-a\"\nscope = \"module:core\"\nexpires = 2027-03-31\napproved-by = \"security-lead\"\n\n"
                + "[[security.exceptions]]\nfingerprint = \"" + "cd".repeat(32) + "\"\nreason = \"r\"\nowner = \"o\"\nscope = \"project\"\nexpires = 2027-01-01\n");
        final var layer = PolicyParser.parse(LayerKind.PROJECT, file, false);
        assertEquals(2, layer.exemptions().size());
        final var first = layer.exemptions().get(0);
        assertEquals(new Exemption(fp, "not reachable", "team-a", "module:core", java.time.LocalDate.of(2027, 3, 31), "security-lead"), first);
        assertEquals(null, layer.exemptions().get(1).approvedBy());
        assertEquals(4, layer.lines().get("exceptions[0]"));
        assertEquals(12, layer.lines().get("exceptions[1]"));
    }

    @Test
    void anIncompleteOrWideExceptionIsAnError() {
        final var fp = "ab".repeat(32);
        final var head = "[[security.exceptions]]\n";
        final var all = "fingerprint = \"" + fp + "\"\nreason = \"r\"\nowner = \"o\"\nscope = \"project\"\nexpires = 2027-01-01\n";
        for (final var missing : List.of("fingerprint", "reason", "owner", "scope", "expires")) {
            final var without = String.join("\n", java.util.Arrays.stream(all.split("\n")).filter(l -> !l.startsWith(missing + " ")).toList()) + "\n";
            assertTrue(error(LayerKind.PROJECT, false, head + without).contains(missing), "without " + missing);
        }
        assertTrue(error(LayerKind.PROJECT, false, head + all.replace(fp, "*")).contains("no wildcard, no part"));
        assertTrue(error(LayerKind.PROJECT, false, head + all.replace(fp, "ab".repeat(16))).contains("64 hexadecimal"));
        assertTrue(error(LayerKind.PROJECT, false, head + all.replace("project", "everything")).contains("scope must be"));
        assertTrue(error(LayerKind.PROJECT, false, head + all.replace("expires = 2027-01-01", "expires = \"never\"")).contains("must be a date"));
        assertTrue(error(LayerKind.PROJECT, false, head + all + "forever = true\n").contains("unknown key forever"));
        assertTrue(error(LayerKind.PROJECT, false, "[security]\nexceptions = 3\n").contains("[[security.exceptions]]"));
    }
}
