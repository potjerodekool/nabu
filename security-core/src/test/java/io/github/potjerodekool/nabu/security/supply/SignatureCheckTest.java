package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.policy.SignatureExemption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.BAD;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.EXCEPTED;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.KEY_MISSING;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.NOT_PINNED;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.UNKNOWN;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.UNSIGNED;
import static io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.VERIFIED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The check of the signatures that the build kept, with real signatures (jspecify 1.0.0, hamcrest 3.0) and the pins of a lock. */
class SignatureCheckTest {

    private static final String JSPECIFY = "41cd49b4ef5876f9e9f691dabac30622339994c4";
    private static final String HAMCREST = "e3a9f95079e84ce201f7cf60bede11eaf1164480";
    private static final String OTHER = "ab".repeat(20);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

    @TempDir
    Path dir;

    private Path project;
    private Path repo;
    private KeyStore store;

    private static byte[] resource(final String name) throws Exception {
        return Files.readAllBytes(Path.of(SignatureCheckTest.class.getResource("/keys/" + name).toURI()));
    }

    private void artifact(final String path, final String name, final String signature) throws Exception {
        final var directory = Files.createDirectories(repo.resolve(path));
        Files.write(directory.resolve(name), resource(name.startsWith("hamcrest") ? "hamcrest-3.0.jar" : "jspecify-1.0.0.jar"));
        if (signature == null) {
            Files.writeString(directory.resolve(name + ".asc.none"), "");
        } else {
            Files.write(directory.resolve(name + ".asc"), resource(signature));
        }
    }

    private String sha(final String path) throws Exception {
        return Signatures.sha256(repo.resolve(path));
    }

    @BeforeEach
    void setUp() throws Exception {
        project = Files.createDirectories(dir.resolve("project"));
        repo = dir.resolve("repo");
        store = new KeyStore(dir.resolve("home"));
        artifact("org/jspecify/jspecify/1.0.0", "jspecify-1.0.0.jar", "jspecify-1.0.0.jar.asc");
        artifact("org/hamcrest/hamcrest/3.0", "hamcrest-3.0.jar", "hamcrest-3.0.jar.asc");
        artifact("com/example/plain/1", "plain-1.jar", null);
        artifact("org/nopin/x/1", "x-1.jar", "jspecify-1.0.0.jar.asc");
        artifact("org/nokey/y/1", "y-1.jar", "jspecify-1.0.0.jar.asc");
        Files.writeString(project.resolve("nabu.lock"), "# nabu.lock\nformat 2\npin org.hamcrest " + HAMCREST + "\npin org.jspecify " + JSPECIFY + "\npin org.nokey " + OTHER
                + "\n\nmodule m\ndeclared " + "c".repeat(64) + "\nartifact org.jspecify:jspecify:1.0.0 compile " + sha("org/jspecify/jspecify/1.0.0/jspecify-1.0.0.jar") + "\nartifact org.hamcrest:hamcrest:3.0 compile " + sha("org/hamcrest/hamcrest/3.0/hamcrest-3.0.jar")
                + "\nartifact com.example:plain:1 compile " + sha("com/example/plain/1/plain-1.jar") + "\nartifact org.nopin:x:1 compile " + sha("org/nopin/x/1/x-1.jar") + "\nartifact org.nokey:y:1 compile " + sha("org/nokey/y/1/y-1.jar")
                + "\nartifact org.unknown:z:1 compile " + "1".repeat(64) + "\n");
        store.write(JSPECIFY, resource("jspecify.key.asc"));
        store.write(HAMCREST, resource("hamcrest.key.asc"));
    }

    private Map<String, SignatureCheck.Entry> check(final byte[] keyring, final List<SignatureExemption> exemptions) {
        return SignatureCheck.check(project, repo, store, keyring, exemptions, TODAY).stream()
                .collect(Collectors.toMap(e -> e.purl().substring("pkg:maven/".length()), e -> e));
    }

    @Test
    void everyStateIsTold() {
        final var by = check(null, List.of());
        assertEquals(VERIFIED, by.get("org.jspecify/jspecify@1.0.0").state());
        assertTrue(by.get("org.jspecify/jspecify@1.0.0").detail().contains(JSPECIFY), by.get("org.jspecify/jspecify@1.0.0").detail());
        assertEquals(BAD, by.get("org.hamcrest/hamcrest@3.0").state(), "signed by a key that had expired when it signed");
        assertTrue(by.get("org.hamcrest/hamcrest@3.0").detail().contains("KEY_NOT_VALID_AT_SIGNING"), by.get("org.hamcrest/hamcrest@3.0").detail());
        assertEquals(UNSIGNED, by.get("com.example/plain@1").state());
        assertEquals(NOT_PINNED, by.get("org.nopin/x@1").state());
        assertTrue(by.get("org.nopin/x@1").detail().contains("deps keys"), "it says what to do");
        assertEquals(KEY_MISSING, by.get("org.nokey/y@1").state());
        assertTrue(by.get("org.nokey/y@1").detail().contains("deps keys fetch " + OTHER), by.get("org.nokey/y@1").detail());
        assertEquals(UNKNOWN, by.get("org.unknown/z@1").state());
        assertEquals(6, by.size());
    }

    @Test
    void aSignatureOfAnotherKeyThanThePinIsBadAndNeverVerified() throws Exception {
        // the pin of the group is a key whose data is in the store, but it did not sign this file
        store.write(HAMCREST, resource("hamcrest.key.asc"));
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock")).replace("pin org.jspecify " + JSPECIFY, "pin org.jspecify " + HAMCREST));
        final var entry = check(null, List.of()).get("org.jspecify/jspecify@1.0.0");
        assertEquals(BAD, entry.state());
    }

    @Test
    void theKeyringOfTheOrganizationIsUsedWhenTheKeyIsNotInTheStore() throws Exception {
        final var empty = new KeyStore(dir.resolve("other-home"));
        final var without = SignatureCheck.check(project, repo, empty, null, List.of(), TODAY).stream().filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow();
        assertEquals(KEY_MISSING, without.state());
        final var with = SignatureCheck.check(project, repo, empty, resource("jspecify.key.asc"), List.of(), TODAY).stream().filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow();
        assertEquals(VERIFIED, with.state());
    }

    @Test
    void anExceptionThatStillCountsExceptsAndOneThatEndedDoesNot() {
        final var future = new SignatureExemption("com.example:plain", "never signed", "team", LocalDate.of(2027, 3, 1));
        final var ended = new SignatureExemption("org.nopin", "old", "team", LocalDate.of(2026, 12, 23));
        final var group = new SignatureExemption("org.hamcrest", "key expired", "team", TODAY);
        final var by = check(null, List.of(future, ended, group));
        assertEquals(EXCEPTED, by.get("com.example/plain@1").state());
        assertEquals(UNSIGNED, by.get("com.example/plain@1").underlying());
        assertEquals(LocalDate.of(2027, 3, 1), by.get("com.example/plain@1").until());
        assertEquals(NOT_PINNED, by.get("org.nopin/x@1").state(), "ended on 2026-12-23");
        assertTrue(by.get("org.nopin/x@1").detail().contains("ended on 2026-12-23"), by.get("org.nopin/x@1").detail());
        assertEquals(EXCEPTED, by.get("org.hamcrest/hamcrest@3.0").state(), "the last day still counts");
        assertEquals(BAD, by.get("org.hamcrest/hamcrest@3.0").underlying());
        assertEquals(VERIFIED, check(null, List.of(new SignatureExemption("org.jspecify", "r", "o", TODAY.plusDays(5)))).get("org.jspecify/jspecify@1.0.0").state(),
                "a verified artifact stays verified");
        assertEquals(UNKNOWN, check(null, List.of(new SignatureExemption("org.unknown", "r", "o", TODAY))).get("org.unknown/z@1").state(), "what was not looked at is not excepted");
    }

    @Test
    void whatIsOnlyForRunningTestsAndWasNotFetchedIsNotUsedButWhatTheBuildUsesIsUnknown() throws Exception {
        final var sha = "1".repeat(64);
        Files.writeString(project.resolve("nabu.lock"), Files.readString(project.resolve("nabu.lock"))
                + "\nmodule m:junit-console\ndeclared " + "d".repeat(64) + "\nartifact org.junit.platform:junit-platform-console:1 compile " + sha
                + "\nartifact org.unknown:z:1 compile " + sha + "\n");
        final var by = check(null, List.of());
        assertEquals(SignatureCheck.State.NOT_USED, by.get("org.junit.platform/junit-platform-console@1").state());
        assertFalse(by.get("org.junit.platform/junit-platform-console@1").problem());
        assertEquals(UNKNOWN, by.get("org.unknown/z@1").state(), "also in a module that the build uses");
    }

    private void ageTheKey(final String fingerprint, final int days) throws Exception {
        Files.setLastModifiedTime(dir.resolve("home/keys/" + fingerprint + ".asc"), java.nio.file.attribute.FileTime.from(TODAY.minusDays(days).atStartOfDay().toInstant(java.time.ZoneOffset.UTC)));
    }

    @Test
    void aKeyThatThePolicyPinsCountsLikeAPinOfTheLock() throws Exception {
        store.write(JSPECIFY, resource("jspecify.key.asc"));
        final java.util.function.Function<List<io.github.potjerodekool.nabu.security.sbom.LockedPin>, SignatureCheck.State> state = pins -> SignatureCheck.check(project, repo, store, null,
                List.of(), TODAY, null, pins).stream().filter(e -> e.purl().contains("org.nopin")).findFirst().orElseThrow().state();
        assertEquals(NOT_PINNED, state.apply(List.of()));
        assertEquals(VERIFIED, state.apply(List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.nopin", JSPECIFY))));
        assertEquals(NOT_PINNED, state.apply(List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.nopin.more", JSPECIFY))), "the group is matched exactly");
        // a pin of the policy for a group that the lock pins too: a key of either verifies
        final var both = SignatureCheck.check(project, repo, store, null, List.of(), TODAY, null, List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.jspecify", "a".repeat(40))));
        assertEquals(VERIFIED, both.stream().filter(e -> e.purl().contains("org.jspecify/jspecify")).findFirst().orElseThrow().state(), "the pin of the lock still works");
    }

    @Test
    void aKeyOnTheRevocationListOfTheOrganizationDoesNotCountButAnotherPinOfTheGroupStillDoes() throws Exception {
        store.write(JSPECIFY, resource("jspecify.key.asc"));
        final var pin = new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.nopin", JSPECIFY);
        final java.util.function.Function<java.util.Set<String>, SignatureCheck.Entry> entry = revoked -> SignatureCheck.check(project, repo, store, null, List.of(), TODAY, null,
                List.of(pin), revoked).stream().filter(e -> e.purl().contains("org.nopin")).findFirst().orElseThrow();
        assertEquals(VERIFIED, entry.apply(java.util.Set.of()).state());
        final var listed = entry.apply(java.util.Set.of(JSPECIFY));
        assertEquals(SignatureCheck.State.BAD, listed.state());
        assertTrue(listed.detail().contains("revocation list of the organization"), listed.detail());
        // a key that is not the one of the group does nothing
        assertEquals(VERIFIED, entry.apply(java.util.Set.of("b".repeat(40))).state());
        // another pin of the group that is not listed still verifies
        final var jspecify = SignatureCheck.check(project, repo, store, null, List.of(), TODAY, null, List.of(new io.github.potjerodekool.nabu.security.sbom.LockedPin("org.jspecify", "a".repeat(40))),
                java.util.Set.of("a".repeat(40))).stream().filter(e -> e.purl().contains("org.jspecify/jspecify")).findFirst().orElseThrow();
        assertEquals(VERIFIED, jspecify.state());
        // the exception of the project can cover it, like any other BAD
        final var excepted = SignatureCheck.check(project, repo, store, null, List.of(new SignatureExemption("org.nopin", "r", "o", TODAY)), TODAY, null, List.of(pin), java.util.Set.of(JSPECIFY))
                .stream().filter(e -> e.purl().contains("org.nopin")).findFirst().orElseThrow();
        assertEquals(EXCEPTED, excepted.state());
    }

    @Test
    void keyDataThatIsTooOldCannotRuleOutARevocationAndRefreshingMakesItCurrent() throws Exception {
        ageTheKey(JSPECIFY, 40);
        final java.util.function.Function<Integer, SignatureCheck.State> state = max -> SignatureCheck.check(project, repo, store, null, List.of(), TODAY, max).stream()
                .filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow().state();
        assertEquals(SignatureCheck.State.KEY_STALE, state.apply(30));
        assertEquals(VERIFIED, state.apply(40), "exactly as old as allowed");
        assertEquals(VERIFIED, state.apply(60));
        assertEquals(VERIFIED, state.apply(null), "without a limit");
        final var stale = SignatureCheck.check(project, repo, store, null, List.of(), TODAY, 30).stream().filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow();
        assertTrue(stale.detail().contains("40 days ago") && stale.detail().contains("deps keys refresh " + JSPECIFY), stale.detail());
        assertTrue(stale.problem());
        // what refresh does: the data is written again
        store.write(JSPECIFY, resource("jspecify.key.asc"));
        Files.setLastModifiedTime(dir.resolve("home/keys/" + JSPECIFY + ".asc"), java.nio.file.attribute.FileTime.from(TODAY.atStartOfDay().toInstant(java.time.ZoneOffset.UTC)));
        assertEquals(VERIFIED, state.apply(30));
        // an exception can cover it, like the other states
        ageTheKey(JSPECIFY, 40);
        final var excepted = SignatureCheck.check(project, repo, store, null, List.of(new SignatureExemption("org.jspecify", "r", "o", TODAY)), TODAY, 30).stream()
                .filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow();
        assertEquals(EXCEPTED, excepted.state());
        assertEquals(SignatureCheck.State.KEY_STALE, excepted.underlying());
    }

    @Test
    void theKeyringOfTheOrganizationIsNotJudgedByTheAgeOfTheKeyStore() throws Exception {
        final var empty = new KeyStore(dir.resolve("other-home"));
        final var entries = SignatureCheck.check(project, repo, empty, resource("jspecify.key.asc"), List.of(), TODAY, 1);
        assertEquals(VERIFIED, entries.stream().filter(e -> e.purl().contains("jspecify")).findFirst().orElseThrow().state());
    }

    @Test
    void withoutALockThereIsNothing() {
        assertTrue(SignatureCheck.check(dir, repo, store, null, List.of(), TODAY).isEmpty());
    }

    private record Out(int code, String out, String err) {
    }

    private Out command(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = SupplyCommand.run("signatures", List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), Map.of(), Instant.parse("2026-12-24T10:00:00Z"), "0.1.0");
        return new Out(code, out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"), err.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"));
    }

    @Test
    void theCommandCountsListsAndSaysWhatToDo() throws IOException {
        final var result = command("--verify", "--project", project.toString(), "--repository", repo.toString());
        assertEquals(1, result.code(), "a bad signature is an exit code 1");
        assertTrue(result.out().contains("6 artifacts in nabu.lock: 1 VERIFIED, 1 UNSIGNED, 1 NOT_PINNED, 1 KEY_MISSING, 1 BAD, 1 UNKNOWN"), result.out());
        assertTrue(result.out().contains("BAD:\n  pkg:maven/org.hamcrest/hamcrest@3.0: KEY_NOT_VALID_AT_SIGNING"), result.out());
        assertTrue(result.out().contains("org.nopin (1 artifacts)"), result.out());
        assertTrue(result.out().contains("Checked offline"), result.out());
    }

    @Test
    void strictFailsForAnythingThatIsNotVerifiedOrExcepted() throws IOException {
        // without the bad one and the unknown one: unsigned, not pinned and key missing remain
        final var lock = Files.readString(project.resolve("nabu.lock")).replaceAll("artifact org.hamcrest:hamcrest:3.0 compile [0-9a-f]{64}\n", "")
                .replace("artifact org.unknown:z:1 compile " + "1".repeat(64) + "\n", "");
        Files.writeString(project.resolve("nabu.lock"), lock);
        assertEquals(0, command("--verify", "--project", project.toString(), "--repository", repo.toString()).code(), "without --strict only a bad signature fails");
        assertEquals(1, command("--verify", "--strict", "--project", project.toString(), "--repository", repo.toString()).code());
        assertEquals(2, command("--strict", "--project", project.toString()).code(), "--strict needs --verify");
    }

    @Test
    void theExceptionsOfThePolicyAreUsed() throws IOException {
        Files.writeString(project.resolve("project.toml"), "[security]\n[[security.dependencies.signature-exceptions]]\nartifact = \"com.example\"\nreason = \"r\"\nowner = \"o\"\nexpires = 2027-01-01\n"
                + "[[security.dependencies.signature-exceptions]]\nartifact = \"org.nopin\"\nreason = \"r\"\nowner = \"o\"\nexpires = 2026-01-01\n");
        final var result = command("--verify", "--project", project.toString(), "--repository", repo.toString());
        assertTrue(result.out().contains("1 EXCEPTED"), result.out());
        assertTrue(result.out().contains("1 NOT_PINNED"), "ended on 2026-01-01: " + result.out());
        assertTrue(result.out().contains("EXCEPTED:\n  pkg:maven/com.example/plain@1"), result.out());
    }
}
