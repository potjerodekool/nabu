package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The revocation list that Nabu fetches (#289): signed by the key of the policy, never older than the one that is kept, never too old to use. */
class RevokedListTest {

    private static final String URL = "https://lists.example.org/revoked.txt";
    private static final String A = "a".repeat(40);
    private static final String B = "b".repeat(40);
    private static final String C = "c".repeat(40);
    private static final Instant T1 = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant T2 = Instant.parse("2026-12-10T10:00:00Z");

    private static final TestPgp.Signer SIGNER = TestPgp.generate();
    private static final TestPgp.Signer OTHER = TestPgp.generate();

    @TempDir
    Path dir;

    private Path home;
    private Path project;
    private final Map<String, byte[]> served = new HashMap<>();

    private record Result(int code, String out, String err) {
    }

    @BeforeEach
    void setUp() throws Exception {
        home = dir.resolve("home");
        project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("nabu.lock"), "# nabu.lock\nformat 1\n\nmodule m\ndeclared " + "c".repeat(64) + "\n");
        policy("revoked-keys-url = \"" + URL + "\"\nrevoked-keys-signer = \"" + SIGNER.fingerprint() + "\"\n");
        new KeyStore(home).write(SIGNER.fingerprint(), SIGNER.publicKey());
    }

    private void policy(final String settings) throws IOException {
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\n" + settings);
    }

    private void serve(final String text, final TestPgp.Signer signer, final Instant signedAt) {
        final var bytes = text.getBytes(StandardCharsets.UTF_8);
        served.put(URL, bytes);
        served.put(URL + ".asc", signer.sign(bytes, signedAt));
    }

    private KeyServer transport() {
        return uri -> {
            final var data = served.get(uri.toString());
            if (data == null) {
                throw new IOException("the server has no such file");
            }
            return data;
        };
    }

    private Result run() {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = KeysCommand.run(List.of("revocations", "--project", project.toString()), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), home, transport());
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Set<String> keys(final Instant now) {
        return RevokedList.all(PolicyFiles.load(project, home, Map.of()), home, now);
    }

    private Path kept() throws IOException {
        try (var files = Files.list(home.resolve("revoked-keys"))) {
            return files.filter(f -> f.toString().endsWith(".txt")).findFirst().orElseThrow();
        }
    }

    @Test
    void aSignedListIsKeptAndCountsAndTheCommandSaysWhatIsNew() throws Exception {
        serve("# the security team\n" + A + " compromised\n" + B + "\n", SIGNER, T1);
        final var first = run();
        assertEquals(0, first.code(), first.err());
        assertTrue(first.out().contains("Kept: 2 keys, signed by " + SIGNER.fingerprint()) && first.out().contains("2 not on the list that you had before:"), first.out());
        assertEquals(Set.of(A, B), keys(Instant.now()));

        serve(A + "\n" + B + "\n" + C + " new\n", SIGNER, T2);
        final var second = run();
        assertTrue(second.out().contains("Kept: 3 keys") && second.out().contains("1 not on the list that you had before:") && second.out().contains("  " + C), second.out());
        assertEquals(Set.of(A, B, C), keys(Instant.now()));
    }

    @Test
    void theKeysOfThePolicyAndOfTheFetchedListCountTogether() throws Exception {
        policy("revoked-keys-url = \"" + URL + "\"\nrevoked-keys-signer = \"" + SIGNER.fingerprint() + "\"\nrevoked-keys = [\"" + C + "\"]\n");
        serve(A + "\n", SIGNER, T1);
        assertEquals(0, run().code());
        assertEquals(Set.of(A, C), keys(Instant.now()));
    }

    @Test
    void aListThatIsNotSignedByTheKeyOfThePolicyIsNotKeptAndDoesNotReplaceWhatIsThere() throws Exception {
        serve(A + "\n", SIGNER, T1);
        assertEquals(0, run().code());
        final var before = Files.readString(kept());

        serve(A + "\n" + B + "\n", OTHER, T2);   // somebody else signed it
        final var refused = run();
        assertTrue(refused.code() != 0, refused.out());
        assertTrue(refused.err().contains("is not signed by " + SIGNER.fingerprint()), refused.err());
        assertEquals(before, Files.readString(kept()), "the list that is kept is unchanged");
        assertEquals(Set.of(A), keys(Instant.now()));

        served.put(URL + ".asc", "not a signature".getBytes(StandardCharsets.UTF_8));
        assertTrue(run().code() != 0);
        served.remove(URL + ".asc");
        final var missing = run();
        assertTrue(missing.code() != 0 && missing.err().contains("could not be fetched"), missing.err());
    }

    @Test
    void anOlderListIsRefusedBecauseItLacksTheNewestRevocations() throws Exception {
        serve(A + "\n" + B + "\n", SIGNER, T2);
        assertEquals(0, run().code());
        serve(A + "\n", SIGNER, T1);   // an old, validly signed list, served again
        final var rolled = run();
        assertTrue(rolled.code() != 0 && rolled.err().contains("an older list is the one without the newest revocations"), rolled.err());
        assertEquals(Set.of(A, B), keys(Instant.now()));
        serve(A + "\n" + B + "\n", SIGNER, T2);   // the same moment is fine (a refresh that changes nothing)
        assertEquals(0, run().code());
    }

    @Test
    void aListThatIsNotAListOfKeysIsNotKept() throws Exception {
        serve("this is a web page\n", SIGNER, T1);
        final var result = run();
        assertTrue(result.code() != 0 && result.err().contains("line 1"), result.err());
        assertFalse(Files.exists(home.resolve("revoked-keys/") ) && Files.list(home.resolve("revoked-keys")).anyMatch(f -> f.toString().endsWith(".txt")), "nothing was kept");
    }

    @Test
    void aListThatWasNotFetchedOrIsTooOldOrChangedSinceIsNeverUsed() throws Exception {
        final var notFetched = assertThrows(IllegalArgumentException.class, () -> keys(Instant.now()));
        assertTrue(notFetched.getMessage().contains("has not been fetched; run: nabu security deps keys revocations"), notFetched.getMessage());

        serve(A + "\n", SIGNER, T1);
        final var now = Instant.now();
        assertEquals(0, run().code());
        assertEquals(Set.of(A), keys(now.plusSeconds(3600 * 24 * 6)), "within the 7 days");
        final var stale = assertThrows(IllegalArgumentException.class, () -> keys(now.plusSeconds(3600L * 24 * 9 + 60)));
        assertTrue(stale.getMessage().contains("fetched 9 days ago") && stale.getMessage().contains("dependencies.revoked-keys-max-age-days = 7"), stale.getMessage());

        // the age comes from the policy
        policy("revoked-keys-url = \"" + URL + "\"\nrevoked-keys-signer = \"" + SIGNER.fingerprint() + "\"\nrevoked-keys-max-age-days = 30\n");
        assertEquals(Set.of(A), keys(now.plusSeconds(3600L * 24 * 9 + 60)));

        // a copy that was changed on the disk does not hold against its signature
        Files.writeString(kept(), "# nothing is revoked\n");
        Files.setLastModifiedTime(kept(), FileTime.from(now));
        final var changed = assertThrows(IllegalArgumentException.class, () -> keys(now));
        assertTrue(changed.getMessage().contains("is not signed by"), changed.getMessage());
    }

    @Test
    void theSignerMustBeNamedAndItsKeyMustBeThere() throws Exception {
        policy("revoked-keys-url = \"" + URL + "\"\n");
        serve(A + "\n", SIGNER, T1);
        final var unnamed = run();
        assertTrue(unnamed.code() != 0 && unnamed.err().contains("needs dependencies.revoked-keys-signer"), unnamed.err());
        assertThrows(IllegalArgumentException.class, () -> keys(Instant.now()));

        policy("revoked-keys-url = \"" + URL + "\"\nrevoked-keys-signer = \"" + SIGNER.fingerprint() + "\"\n");
        Files.delete(home.resolve("keys/" + SIGNER.fingerprint() + ".asc"));
        final var unknown = run();
        assertTrue(unknown.code() != 0 && unknown.err().contains("is not in the key store; run: nabu security deps keys fetch " + SIGNER.fingerprint()), unknown.err());
    }

    @Test
    void aProjectWithoutAnAddressHasNothingToFetch() throws Exception {
        policy("");
        final var result = run();
        assertTrue(result.code() != 0 && result.err().contains("revoked-keys-url"), result.err());
    }
}
