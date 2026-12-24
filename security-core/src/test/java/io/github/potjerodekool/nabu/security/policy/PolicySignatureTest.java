package io.github.potjerodekool.nabu.security.policy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.developer;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.organization;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.project;
import static io.github.potjerodekool.nabu.security.policy.PolicyTestSupport.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The settings of the check of OpenPGP signatures of dependencies (#289, part 2d-1): they are read, layered and shown; nothing uses them yet. */
class PolicySignatureTest {

    private static final String EXCEPTION = "[[security.dependencies.signature-exceptions]]\nartifact = \"javax.inject:javax.inject\"\n"
            + "reason = \"never signed\"\nowner = \"team\"\nexpires = 2027-03-31\n";

    @TempDir
    Path dir;

    private String error(final LayerKind kind, final String text) {
        final var file = write(dir, "e" + Math.abs(text.hashCode()) + "/x.toml", "[security]\nformat = 1\n" + text);
        return assertThrows(PolicyException.class, () -> PolicyParser.parse(kind, file, true)).getMessage();
    }

    private static final String KEY = "[[security.dependencies.signature-keys]]\ngroup = \"org.jspecify\"\nfingerprint = \"41CD49B4EF5876F9E9F691DABAC30622339994C4\"\nreason = \"compared with jspecify.dev\"\n";

    @Test
    void aPolicyCanPinTheKeyOfAGroupAndOnlyTheOrganizationAndTheProjectMay() {
        final var org = organization(dir, "[security.dependencies]\nrequire-signature = \"fail\"\n" + KEY);
        final var policy = PolicyResolver.resolve(List.of(org, project(dir, KEY.replace("jspecify", "other").replace("41CD49B4EF5876F9E9F691DABAC30622339994C4", "a".repeat(40)))));
        assertEquals(2, policy.keyPins().size());
        assertEquals("org.jspecify", policy.keyPins().get(0).pin().group());
        assertEquals("41cd49b4ef5876f9e9f691dabac30622339994c4", policy.keyPins().get(0).pin().fingerprint(), "lower case");
        assertEquals("compared with jspecify.dev", policy.keyPins().get(0).pin().reason());
        assertTrue(policy.describe().contains("signature key org.jspecify 41cd49b4ef5876f9e9f691dabac30622339994c4"), policy.describe());
        assertTrue(PolicyResolver.resolve(List.of()).keyPins().isEmpty());

        final var developer = write(dir, "dev/security.toml", "[security]\nformat = 1\n" + KEY);
        final var refused = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, PolicyParser.parse(LayerKind.DEVELOPER, developer, true))));
        assertTrue(refused.getMessage().contains("may not pin keys"), refused.getMessage());
    }

    @Test
    void theRevocationListOfTheOrganizationHoldsFullFingerprintsAndOnlyGrows() {
        final var org = organization(dir, "[security.dependencies]\nrevoked-keys = [\"41CD 49B4EF5876F9E9F691DABAC30622339994C4\"]\n");
        assertEquals(java.util.Set.of("41cd49b4ef5876f9e9f691dabac30622339994c4"), PolicyResolver.resolve(List.of(org)).revokedDependencyKeys());
        final var more = PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys = [\"41cd49b4ef5876f9e9f691dabac30622339994c4\", \"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\"]\n"))).revokedDependencyKeys();
        assertEquals(2, more.size());
        final var fewer = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys = []\n"))));
        assertTrue(fewer.getMessage().contains("weaker"), fewer.getMessage());
        assertTrue(PolicyResolver.resolve(List.of()).revokedDependencyKeys().isEmpty());
        assertTrue(error(LayerKind.ORGANIZATION, "[security.dependencies]\nrevoked-keys = [\"BAC30622339994C4\"]\n").contains("full fingerprint"));
        assertTrue(error(LayerKind.ORGANIZATION, "[security.dependencies]\nrevoked-keys = \"x\"\n").contains("list of full fingerprints"));
    }

    @Test
    void theRevocationListCanBeAFileThatIsReadNextToThePolicyAndAddsToTheList() throws Exception {
        final var a = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        final var b = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        java.nio.file.Files.writeString(dir.resolve("revoked.txt"), "# keys that we no longer trust\r\n\r\n41CD 49B4EF5876F9E9F691DABAC30622339994C4 compromised 2026-12-01\r\n  " + b + "  \n# the end\n");
        final var org = organization(dir, "[security.dependencies]\nrevoked-keys = [\"" + a + "\"]\nrevoked-keys-file = \"revoked.txt\"\n");
        final var policy = PolicyResolver.resolve(List.of(org));
        assertTrue(policy.revokedDependencyKeysFile().endsWith("revoked.txt"), policy.revokedDependencyKeysFile());
        assertEquals(java.util.Set.of("41cd49b4ef5876f9e9f691dabac30622339994c4", a, b), RevokedKeysFile.all(policy));
        assertEquals(java.util.Set.of(a), policy.revokedDependencyKeys(), "the list in the policy is only what is in the policy");
        // the layer below cannot name another file (that would replace the list)
        java.nio.file.Files.writeString(dir.resolve("other.txt"), "");
        final var other = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys-file = \"other.txt\"\n"))));
        assertTrue(other.getMessage().contains("weaker") || other.getMessage().contains("revoked-keys-file"), other.getMessage());
    }

    @Test
    void theAddressOfTheRevocationListIsHttpsAndItsSignerAFullFingerprintAndALowerLayerCannotChangeThem() throws Exception {
        final var signer = "41cd49b4ef5876f9e9f691dabac30622339994c4";
        final var org = organization(dir, "[security.dependencies]\nrevoked-keys-url = \"https://lists.example.org/revoked.txt\"\nrevoked-keys-signer = \"41CD 49B4EF5876F9E9F691DABAC30622339994C4\"\nrevoked-keys-max-age-days = 3\n");
        final var policy = PolicyResolver.resolve(List.of(org));
        assertEquals("https://lists.example.org/revoked.txt", policy.revokedDependencyKeysUrl());
        assertEquals(signer, policy.revokedDependencyKeysSigner());
        assertEquals(3, policy.revokedDependencyKeysMaxAgeDays());
        assertEquals(7, PolicyResolver.resolve(List.of(organization(dir, "[security.dependencies]\n"))).revokedDependencyKeysMaxAgeDays());
        assertTrue(error(LayerKind.ORGANIZATION, "[security.dependencies]\nrevoked-keys-url = \"http://lists.example.org/revoked.txt\"\n").contains("must be an https address"));
        assertTrue(error(LayerKind.ORGANIZATION, "[security.dependencies]\nrevoked-keys-url = \"/etc/revoked.txt\"\n").contains("must be an https address"));
        assertTrue(error(LayerKind.ORGANIZATION, "[security.dependencies]\nrevoked-keys-signer = \"BAC30622339994C4\"\n").contains("full fingerprint"));
        // a lower layer cannot name another list or another signer, and can only shorten the age
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys-url = \"https://elsewhere.example.org/r.txt\"\n"))));
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys-signer = \"" + "a".repeat(40) + "\"\n"))));
        assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys-max-age-days = 30\n"))));
        assertEquals(1, PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrevoked-keys-max-age-days = 1\n"))).revokedDependencyKeysMaxAgeDays());
    }

    @Test
    void aRevocationListFileThatIsNotAListOfKeysIsAnErrorWithItsLineAndNeverAShorterList() throws Exception {
        final var file = dir.resolve("bad.txt");
        java.nio.file.Files.writeString(file, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n\nBAC30622339994C4 a key id\naaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");
        final var failure = assertThrows(IllegalArgumentException.class, () -> RevokedKeysFile.read(file));
        assertTrue(failure.getMessage().contains("line 3") && failure.getMessage().contains("full fingerprint"), failure.getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> RevokedKeysFile.read(dir.resolve("missing.txt"))).getMessage().contains("cannot be read"));
        assertEquals(java.util.Set.of(), RevokedKeysFile.read(write(dir, "empty.txt", "# nothing yet\n")));
    }

    @Test
    void aPinOfThePolicyNeedsAFullFingerprintAndOneGroup() {
        assertTrue(error(LayerKind.ORGANIZATION, "[[security.dependencies.signature-keys]]\ngroup = \"org.jspecify\"\nfingerprint = \"BAC30622339994C4\"\n").contains("40 hexadecimal"));
        assertTrue(error(LayerKind.ORGANIZATION, "[[security.dependencies.signature-keys]]\ngroup = \"org.jspecify:jspecify\"\nfingerprint = \"41cd49b4ef5876f9e9f691dabac30622339994c4\"\n").contains("one group id"));
        assertTrue(error(LayerKind.ORGANIZATION, "[[security.dependencies.signature-keys]]\ngroup = \"org.*\"\nfingerprint = \"41cd49b4ef5876f9e9f691dabac30622339994c4\"\n").contains("one group id"));
        assertTrue(error(LayerKind.ORGANIZATION, "[[security.dependencies.signature-keys]]\nfingerprint = \"41cd49b4ef5876f9e9f691dabac30622339994c4\"\n").contains("group is required"));
        assertTrue(error(LayerKind.ORGANIZATION, "[[security.dependencies.signature-keys]]\ngroup = \"a\"\nfingerprint = \"41cd49b4ef5876f9e9f691dabac30622339994c4\"\nowner = \"x\"\n").contains("unknown key owner"));
    }

    @Test
    void withoutASettingNothingIsChecked() {
        final var policy = PolicyResolver.resolve(List.of());
        assertEquals(SignatureMode.OFF, policy.requireDependencySignature());
        assertNull(policy.dependencyKeyring());
        assertEquals(30, policy.keyMaxAgeDays());
        assertTrue(policy.signatureExemptions().isEmpty());
        assertTrue(policy.describe().contains("dependencies.require-signature = \"off\""), policy.describe());
    }

    @Test
    void theModeTheKeyringAndTheExceptionsAreRead() {
        final var policy = PolicyResolver.resolve(List.of(organization(dir,
                "[security.dependencies]\nrequire-signature = \"warn\"\nkeyring = \"keys/org.asc\"\n" + EXCEPTION
                        + "[[security.dependencies.signature-exceptions]]\nartifact = \"org.example\"\nreason = \"r\"\nowner = \"o\"\nexpires = 2027-01-01\n")));
        assertEquals(SignatureMode.WARN, policy.requireDependencySignature());
        assertEquals(dir.resolve("keys/org.asc").toAbsolutePath().normalize().toString(), policy.dependencyKeyring(), "relative to the policy file");
        final var all = policy.signatureExemptions();
        assertEquals(2, all.size());
        final var first = all.get(0).exemption();
        assertEquals(new SignatureExemption("javax.inject:javax.inject", "never signed", "team", LocalDate.of(2027, 3, 31)), first);
        assertTrue(first.covers("javax.inject", "javax.inject"));
        assertFalse(first.covers("javax.inject", "other"));
        assertTrue(all.get(1).exemption().covers("org.example", "anything"), "a group covers its artifacts");
        assertTrue(first.isActiveOn(LocalDate.of(2027, 3, 31)));
        assertFalse(first.isActiveOn(LocalDate.of(2027, 4, 1)));
        assertTrue(policy.describe().contains("signature exception javax.inject:javax.inject until 2027-03-31 owner team"), policy.describe());
        assertTrue(all.get(0).origin().toString().contains("org-policy.toml"));
    }

    @Test
    void theAgeOfKeyDataCanBeShortenedByALowerLayerButNotLengthened() {
        final var org = organization(dir, "[security.dependencies]\nkey-max-age-days = 14\n");
        assertEquals(7, PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nkey-max-age-days = 7\n"))).keyMaxAgeDays());
        final var longer = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nkey-max-age-days = 60\n"))));
        assertTrue(longer.getMessage().contains("weaker"), longer.getMessage());
        assertTrue(error(LayerKind.PROJECT, "[security.dependencies]\nkey-max-age-days = 0\n").contains("from 1 to 36500"));
    }

    @Test
    void aProjectCanMakeTheModeStricterButNotWeaker() {
        final var org = organization(dir, "[security.dependencies]\nrequire-signature = \"warn\"\n");
        assertEquals(SignatureMode.FAIL, PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrequire-signature = \"fail\"\n"))).requireDependencySignature());
        final var weaker = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(List.of(org, project(dir, "[security.dependencies]\nrequire-signature = \"off\"\n"))));
        assertTrue(weaker.getMessage().contains("weaker"), weaker.getMessage());
        // the project may relax what the defaults say (nothing was required by a higher layer)
        assertEquals(SignatureMode.OFF, PolicyResolver.resolve(List.of(project(dir, "[security.dependencies]\nrequire-signature = \"off\"\n"))).requireDependencySignature());
    }

    @Test
    void developerPreferencesCannotHaveSignatureExceptions() {
        final var layers = List.of(developer(dir, EXCEPTION));
        final var e = assertThrows(PolicyException.class, () -> PolicyResolver.resolve(layers));
        assertTrue(e.getMessage().contains("may not have exceptions"), e.getMessage());
    }

    @Test
    void aWrongModeOrAnIncompleteOrWideExceptionIsAnError() {
        assertTrue(error(LayerKind.PROJECT, "[security.dependencies]\nrequire-signature = \"strict\"\n").contains("must be one of off, warn, fail"));
        assertTrue(error(LayerKind.PROJECT, "[security.dependencies]\nrequire-signature = true\n").contains("must be one of off, warn, fail"));
        final var all = "artifact = \"org.example\"\nreason = \"r\"\nowner = \"o\"\nexpires = 2027-01-01\n";
        final var head = "[[security.dependencies.signature-exceptions]]\n";
        for (final var missing : List.of("artifact", "reason", "owner", "expires")) {
            final var without = String.join("\n", java.util.Arrays.stream(all.split("\n")).filter(l -> !l.startsWith(missing + " ")).toList()) + "\n";
            assertTrue(error(LayerKind.PROJECT, head + without).contains(missing), "without " + missing);
        }
        assertTrue(error(LayerKind.PROJECT, head + all.replace("org.example", "org.*")).contains("no wildcard"));
        assertTrue(error(LayerKind.PROJECT, head + all.replace("org.example", "org.example:a:1.0")).contains("no wildcard, no version"));
        assertTrue(error(LayerKind.PROJECT, head + all.replace("expires = 2027-01-01", "expires = \"never\"")).contains("must be a date"));
        assertTrue(error(LayerKind.PROJECT, head + all + "forever = true\n").contains("unknown key forever"));
        assertTrue(error(LayerKind.PROJECT, "[security.dependencies]\nsignature-exceptions = 3\n").contains("must be a list of tables"));
    }
}
