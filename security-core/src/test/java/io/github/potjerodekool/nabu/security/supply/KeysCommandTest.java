package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedPin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeysCommandTest {

    private static final String JSPECIFY = "41cd49b4ef5876f9e9f691dabac30622339994c4";
    private static final String HAMCREST = "e3a9f95079e84ce201f7cf60bede11eaf1164480";
    private static final String LOCK = "# nabu.lock: written by nabu build. Commit it.\nformat 1\n\nmodule m\ndeclared " + "c".repeat(64) + "\n";

    @TempDir
    Path dir;

    private final List<URI> asked = new ArrayList<>();
    /** What the fake keyserver answers: the key data by fingerprint, an error otherwise. */
    private final java.util.Map<String, byte[]> server = new java.util.HashMap<>();

    private record Result(int code, String out, String err) {
    }

    private static byte[] key(final String name) throws Exception {
        return Files.readAllBytes(Path.of(KeysCommandTest.class.getResource("/keys/" + name).toURI()));
    }

    private KeyServer keyServer() {
        return uri -> {
            asked.add(uri);
            final var search = uri.getQuery().substring(uri.getQuery().indexOf("search=0x") + 9);
            final var data = server.get(search);
            if (data == null) {
                throw new IOException("the keyserver has no such key");
            }
            return data;
        };
    }

    private Result run(final String... args) {
        final var out = new ByteArrayOutputStream();
        final var err = new ByteArrayOutputStream();
        final int code = KeysCommand.run(List.of(args), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8),
                dir.resolve("home"), keyServer());
        return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Path project() throws Exception {
        final var project = Files.createDirectories(dir.resolve("project"));
        Files.writeString(project.resolve("nabu.lock"), LOCK);
        return project;
    }

    private Path stored(final String fingerprint) {
        return dir.resolve("home/keys/" + fingerprint + ".asc");
    }

    @Test
    void fetchAsksTheKeyserverForTheFullFingerprintKeepsTheKeyAndPinsNothing() throws Exception {
        server.put(JSPECIFY, key("jspecify.key.asc"));
        final var result = run("fetch", JSPECIFY);
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of(URI.create("https://keyserver.ubuntu.com/pks/lookup?op=get&options=mr&search=0x" + JSPECIFY)), asked);
        assertTrue(Files.isRegularFile(stored(JSPECIFY)));
        assertTrue(result.out().contains("fingerprint  " + JSPECIFY), result.out());
        assertTrue(result.out().contains("RSA"), result.out());
        assertTrue(result.out().contains("it learns which key you want"), result.out());
        assertTrue(result.out().contains("Nothing is trusted yet"), result.out());
        assertFalse(result.out().contains("BEGIN PGP"), "no key material in the output");
    }

    @Test
    void aKeyserverOfTheirOwnChoiceMustBeHttps() throws Exception {
        server.put(JSPECIFY, key("jspecify.key.asc"));
        final var other = run("fetch", JSPECIFY, "--keyserver", "https://keys.openpgp.org/");
        assertEquals(0, other.code(), other.err());
        assertEquals("keys.openpgp.org", asked.get(0).getHost());
        final var plain = run("fetch", JSPECIFY, "--keyserver", "http://keys.example.org");
        assertEquals(1, plain.code());
        assertTrue(plain.err().contains("https"), plain.err());
        assertEquals(1, asked.size(), "nothing was asked of the plain http address");
    }

    @Test
    void aShortKeyIdIsRefusedBeforeAnythingIsAsked() throws Exception {
        final var result = run("fetch", "bac30622339994c4");
        assertEquals(1, result.code());
        assertTrue(result.err().contains("full fingerprint") || result.err().contains("not a full fingerprint"), result.err());
        assertTrue(asked.isEmpty());
    }

    @Test
    void anAnswerWithAnotherKeyIsNeverKept() throws Exception {
        server.put(JSPECIFY, key("hamcrest.key.asc"));   // the server gives another key for the fingerprint that was asked
        final var result = run("fetch", JSPECIFY);
        assertEquals(1, result.code());
        assertTrue(result.err().contains("holds no key with the fingerprint"), result.err());
        assertFalse(Files.exists(stored(JSPECIFY)));
        assertFalse(Files.exists(stored(HAMCREST)));
        server.put(JSPECIFY, "not a key".getBytes(StandardCharsets.UTF_8));
        assertEquals(1, run("fetch", JSPECIFY).code());
        assertEquals(1, run("fetch", HAMCREST).code(), "the keyserver has no such key");
        assertFalse(Files.exists(dir.resolve("home/keys")) && Files.list(dir.resolve("home/keys")).findAny().isPresent());
    }

    @Test
    void aKeyCanBeReadFromAFileInstead() throws Exception {
        final var file = Files.write(dir.resolve("org-keys.asc"), key("jspecify.key.asc"));
        final var result = run("fetch", JSPECIFY, "--from", file.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(asked.isEmpty(), "no keyserver was asked");
        assertTrue(Files.isRegularFile(stored(JSPECIFY)));
        assertEquals(1, run("fetch", JSPECIFY, "--from", dir.resolve("none.asc").toString()).code());
    }

    @Test
    void aPinNeedsTheKeyAndTheFullFingerprintAgainAndIsWrittenToTheLock() throws Exception {
        final var project = project();
        // not fetched yet
        final var missing = run("pin", "org.jspecify", JSPECIFY, "--project", project.toString());
        assertEquals(1, missing.code());
        assertTrue(missing.err().contains("not in the key store"), missing.err());

        server.put(JSPECIFY, key("jspecify.key.asc"));
        assertEquals(0, run("fetch", JSPECIFY).code());

        final var shown = run("pin", "org.jspecify", JSPECIFY, "--project", project.toString());
        assertEquals(1, shown.code(), "without --accept nothing is written");
        assertTrue(shown.out().contains("repeat the command with --accept " + JSPECIFY), shown.out());
        assertEquals(LOCK, Files.readString(project.resolve("nabu.lock")));

        final var wrong = run("pin", "org.jspecify", JSPECIFY, "--accept", HAMCREST, "--project", project.toString());
        assertEquals(2, wrong.code());
        assertEquals(LOCK, Files.readString(project.resolve("nabu.lock")));
        assertEquals(2, run("pin", "org.jspecify", JSPECIFY, "--accept", "bac30622339994c4", "--project", project.toString()).code());

        final var done = run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY.toUpperCase(), "--project", project.toString());
        assertEquals(0, done.code(), done.err());
        assertEquals(List.of(new LockedPin("org.jspecify", JSPECIFY)), LockReader.readPins(project.resolve("nabu.lock")));
        assertTrue(Files.readString(project.resolve("nabu.lock")).contains("format 2\npin org.jspecify " + JSPECIFY + "\n"));

        assertTrue(run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString()).out().contains("already pinned"));

        final var listed = run("list", "--project", project.toString());
        assertEquals(0, listed.code());
        assertTrue(listed.out().contains("org.jspecify  " + JSPECIFY + "  key fetched"), listed.out());
        assertTrue(listed.out().contains("data from today (nabu security deps keys refresh " + JSPECIFY + " to learn of a revocation)"), listed.out());

        final var gone = run("unpin", "org.jspecify", "--project", project.toString());
        assertEquals(0, gone.code(), gone.err());
        assertEquals(LOCK, Files.readString(project.resolve("nabu.lock")), "the lock is what it was");
        assertEquals(1, run("unpin", "org.jspecify", "--project", project.toString()).code());
    }

    @Test
    void aPinNeedsANabuLockAndAGroup() throws Exception {
        server.put(JSPECIFY, key("jspecify.key.asc"));
        run("fetch", JSPECIFY);
        final var none = Files.createDirectories(dir.resolve("empty"));
        final var noLock = run("pin", "org.a", JSPECIFY, "--accept", JSPECIFY, "--project", none.toString());
        assertEquals(1, noLock.code());
        assertTrue(noLock.err().contains("nabu.lock"), noLock.err());
        assertEquals(1, run("pin", "../x", JSPECIFY, "--accept", JSPECIFY, "--project", project().toString()).code());
    }

    @Test
    void refreshAsksAgainAndKeepsTheOldKeyWhenItFails() throws Exception {
        final var project = project();
        server.put(JSPECIFY, key("jspecify.key.asc"));
        run("fetch", JSPECIFY);
        run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString());
        asked.clear();

        final var same = run("refresh", "--project", project.toString());
        assertEquals(0, same.code(), same.err());
        assertTrue(same.out().contains(JSPECIFY + ": unchanged"), same.out());
        assertEquals(1, asked.size());

        final var before = Files.readAllBytes(stored(JSPECIFY));
        server.put(JSPECIFY, key("hamcrest.key.asc"));
        final var wrong = run("refresh", "--project", project.toString());
        assertEquals(1, wrong.code());
        assertTrue(wrong.err().contains("the key store is unchanged"), wrong.err());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(stored(JSPECIFY))));

        assertTrue(run("refresh", "--project", project().toString().replace("project", "none")).out().contains("Nothing to refresh"));
    }

    @Test
    void aRevocationWithoutTheKeyRevokesTheStoredKeyAndIsNeverUndone() throws Exception {
        final var signer = TestPgp.generate();
        final var fingerprint = signer.fingerprint();
        server.put(fingerprint, signer.publicKey());
        assertEquals(0, run("fetch", fingerprint).code());

        // a revocation that another key made changes nothing
        server.put(fingerprint, TestPgp.generate().revocation());
        final var foreign = run("refresh", fingerprint);
        assertEquals(1, foreign.code(), foreign.out());
        assertFalse(new KeyStore(dir.resolve("home")).read(fingerprint) == null);
        assertFalse(PgpKeys.describe(Files.readAllBytes(stored(fingerprint)), fingerprint).revoked());

        // keyserver.ubuntu.com answers like this for some revoked keys
        server.put(fingerprint, signer.revocation());
        final var revoked = run("refresh", fingerprint);
        assertEquals(0, revoked.code(), revoked.err());
        assertTrue(revoked.out().contains("now REVOKED"), revoked.out());
        assertTrue(PgpKeys.describe(Files.readAllBytes(stored(fingerprint)), fingerprint).revoked());

        final var again = run("refresh", fingerprint);
        assertEquals(0, again.code(), again.err());
        assertTrue(again.out().contains("unchanged"), again.out());

        // without the key there is nothing to check the revocation with: it is said, and nothing is kept
        final var other = TestPgp.generate();
        server.put(other.fingerprint(), other.revocation());
        final var unknown = run("fetch", other.fingerprint());
        assertEquals(1, unknown.code());
        assertTrue(unknown.err().contains("do not trust the key"), unknown.err());

        // a server that leaves the revocation out again does not undo it
        server.put(fingerprint, signer.publicKey());
        final var back = run("refresh", fingerprint);
        assertEquals(0, back.code(), back.err());
        assertTrue(back.out().contains("lacks the revocation"), back.out());
        assertTrue(PgpKeys.describe(Files.readAllBytes(stored(fingerprint)), fingerprint).revoked());
    }

    @Test
    void suggestSaysWhichKeyTheSignaturesClaimAndPinsNothing() throws Exception {
        final var project = project();
        final var jar = Files.createDirectories(dir.resolve("home/repository/org/jspecify/jspecify/1.0.0"));
        Files.write(jar.resolve("jspecify-1.0.0.jar"), key("jspecify-1.0.0.jar"));
        Files.write(jar.resolve("jspecify-1.0.0.jar.asc"), key("jspecify-1.0.0.jar.asc"));
        Files.writeString(project.resolve("nabu.lock"), LOCK + "artifact org.jspecify:jspecify:1.0.0 compile " + io.github.potjerodekool.nabu.security.supply.Signatures.sha256(jar.resolve("jspecify-1.0.0.jar")) + "\n");

        final var before = run("suggest", "--project", project.toString());
        assertEquals(0, before.code(), before.err());
        assertTrue(before.out().contains("only SAY which key made them"), before.out());
        assertTrue(before.out().contains("org.jspecify (1 artifact)"), before.out());
        assertTrue(before.out().contains("signed with key id "), before.out());
        assertTrue(before.out().contains("not in your key store"), before.out());
        assertFalse(before.out().contains("keys pin org.jspecify"), "it does not offer a pin for a key that has not been looked at: " + before.out());

        server.put(JSPECIFY, key("jspecify.key.asc"));
        assertEquals(0, run("fetch", JSPECIFY).code());
        final var after = run("suggest", "--project", project.toString());
        assertTrue(after.out().contains("in your key store, primary key " + JSPECIFY), after.out());
        assertTrue(after.out().contains("nabu security deps keys pin org.jspecify " + JSPECIFY + " --accept " + JSPECIFY), after.out());
        assertEquals(LOCK + "artifact org.jspecify:jspecify:1.0.0 compile " + io.github.potjerodekool.nabu.security.supply.Signatures.sha256(jar.resolve("jspecify-1.0.0.jar")) + "\n",
                Files.readString(project.resolve("nabu.lock")), "nothing is written");

        // once the group has a pin there is nothing left to suggest for it
        assertEquals(0, run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString()).code());
        assertTrue(run("suggest", "--project", project.toString()).out().contains("has a pin."));
        assertEquals(2, run("suggest", "extra").code());
    }

    @Test
    void aKeyThatThePolicyPinsIsListedAndNotSuggestedAgain() throws Exception {
        final var project = project();
        final var jar = Files.createDirectories(dir.resolve("home/repository/org/jspecify/jspecify/1.0.0"));
        Files.write(jar.resolve("jspecify-1.0.0.jar"), key("jspecify-1.0.0.jar"));
        Files.write(jar.resolve("jspecify-1.0.0.jar.asc"), key("jspecify-1.0.0.jar.asc"));
        Files.writeString(project.resolve("nabu.lock"), LOCK + "artifact org.jspecify:jspecify:1.0.0 compile " + io.github.potjerodekool.nabu.security.supply.Signatures.sha256(jar.resolve("jspecify-1.0.0.jar")) + "\n");
        assertTrue(run("suggest", "--project", project.toString()).out().contains("org.jspecify (1 artifact)"));
        // without a kept signature there is nothing to suggest, which is not the same as everything being pinned
        Files.delete(jar.resolve("jspecify-1.0.0.jar.asc"));
        final var unsigned = run("suggest", "--project", project.toString()).out();
        assertTrue(unsigned.contains("not every group") && unsigned.contains("1 have no signature in") && !unsigned.contains("has a pin."), unsigned);
        Files.write(jar.resolve("jspecify-1.0.0.jar.asc"), key("jspecify-1.0.0.jar.asc"));
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\nrequire-signature = \"warn\"\n[[security.dependencies.signature-keys]]\ngroup = \"org.jspecify\"\nfingerprint = \"" + JSPECIFY + "\"\n");
        assertTrue(run("suggest", "--project", project.toString()).out().contains("Nothing to suggest"));
        server.put(JSPECIFY, key("jspecify.key.asc"));
        assertEquals(0, run("fetch", JSPECIFY).code());
        final var listed = run("list", "--project", project.toString()).out();
        assertTrue(listed.contains("Pins of the policy"), listed);
        assertTrue(listed.contains("org.jspecify  " + JSPECIFY + "  key fetched"), listed);
        assertFalse(listed.contains("Fetched, not pinned"), listed);
    }

    @Test
    void aKeyOnTheRevocationListOfTheOrganizationIsNotPinnedAndIsShownAsSuch() throws Exception {
        final var project = project();
        server.put(JSPECIFY, key("jspecify.key.asc"));
        assertEquals(0, run("fetch", JSPECIFY).code());
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\nrevoked-keys = [\"" + JSPECIFY + "\"]\n");
        final var refused = run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("revocation list of the organization"), refused.err());
        assertFalse(Files.readString(project.resolve("nabu.lock")).contains("pin org.jspecify"), "nothing is written");
        // a pin that was made before the key was listed is shown as listed
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\n");
        assertEquals(0, run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString()).code());
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\nrevoked-keys = [\"" + JSPECIFY + "\"]\n");
        final var listed = run("list", "--project", project.toString()).out();
        assertTrue(listed.contains("org.jspecify  " + JSPECIFY + "  ON THE REVOCATION LIST OF THE ORGANIZATION"), listed);
    }

    @Test
    void aKeyInTheRevocationListFileIsNotPinnedEither() throws Exception {
        final var project = project();
        server.put(JSPECIFY, key("jspecify.key.asc"));
        assertEquals(0, run("fetch", JSPECIFY).code());
        Files.writeString(project.resolve("revoked.txt"), "# withdrawn\n" + JSPECIFY + " compromised\n");
        Files.writeString(project.resolve("project.toml"), "[security.dependencies]\nrevoked-keys-file = \"revoked.txt\"\n");
        final var refused = run("pin", "org.jspecify", JSPECIFY, "--accept", JSPECIFY, "--project", project.toString());
        assertEquals(1, refused.code());
        assertTrue(refused.err().contains("revocation list of the organization"), refused.err());
    }

    @Test
    void whatAKeySaysOfItselfIsShownWithoutControlCharacters() {
        assertEquals("evil?[2J name", KeysCommand.clean("evil\u001b[2J name"));
        assertEquals(120, KeysCommand.clean("x".repeat(500)).length());
    }

    @Test
    void theCommandLineIsChecked() {
        assertEquals(2, run().code());
        assertEquals(2, run("bogus").code());
        assertEquals(2, run("fetch").code());
        assertEquals(2, run("fetch", JSPECIFY, "--nope", "x").code());
        assertEquals(2, run("fetch", JSPECIFY, "--keyserver").code());
        assertEquals(2, run("list", "extra").code());
        assertThrows(IllegalArgumentException.class, () -> new KeyStore(dir).read("short"));
    }
}
