package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.pgp.PgpKeyException;
import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.pgp.PgpVerifier;
import io.github.potjerodekool.nabu.security.policy.SignatureExemption;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedArtifact;
import io.github.potjerodekool.nabu.security.sbom.LockedPin;
import io.github.potjerodekool.nabu.security.sbom.SbomException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the OpenPGP signatures that the build kept ({@code <file>.asc}, see {@link SignatureReport}) of the artifacts of {@code nabu.lock} against the pin of their
 * group and the key of that pin (the key store, or the keyring of the organization). It reads and writes nothing else, and uses no network. What the result means
 * for a build is up to the policy ({@code dependencies.require-signature}, part 2d-3); this class only says what is the case.
 */
public final class SignatureCheck {

    /** The state of one artifact. */
    public enum State {
        /** The signature verifies with the pinned key of the group. */
        VERIFIED,
        /** The repository has no signature for it. */
        UNSIGNED,
        /** There is a signature, and the group has no pin in nabu.lock. */
        NOT_PINNED,
        /** There is a signature and a pin, and the key of the pin is not in the key store or the keyring. */
        KEY_MISSING,
        /**
         * There is a signature, a pin and a key, and the signature verifies, but the key data in the key store is older than {@code dependencies.key-max-age-days}: a
         * revocation since then cannot be known to an offline build. {@code nabu security deps keys refresh} makes it current.
         */
        KEY_STALE,
        /** There is a signature, a pin and a key, and the signature does not hold: it does not verify, or the key is revoked, was not valid at signing, or cannot sign. */
        BAD,
        /** One of the states above, accepted by a signature exception that still counts. */
        EXCEPTED,
        /**
         * In the lock only for running the tests (the test launcher, a lock group {@code <module>:junit-console}), and this build did not fetch it, so nothing of it ran.
         * {@code nabu test} fetches it before the gate looks, and then it is checked like the rest.
         */
        NOT_USED,
        /** Not looked at: the file or the signature was never fetched (cached before signatures were kept, fetched offline). Nothing can be said. */
        UNKNOWN
    }

    /**
     * @param purl    the package URL
     * @param group   the group id
     * @param state   the state; for {@code EXCEPTED} {@code underlying} says what was excepted
     * @param detail  what is the case and what to do about it, one line
     * @param until   for {@code EXCEPTED} the last day of the exception, else null
     * @param key     for {@code VERIFIED} the full fingerprint of the key that signed, else null
     */
    public record Entry(String purl, String group, State state, State underlying, String detail, LocalDate until, String key) {

        public boolean problem() {
            return state != State.VERIFIED && state != State.EXCEPTED && state != State.NOT_USED;
        }
    }

    private SignatureCheck() {
    }

    /**
     * @param keyring the data of the keyring of the organization, or null
     */
    public static List<Entry> check(final Path projectRoot, final Path repository, final KeyStore store, final byte[] keyring,
                                    final List<SignatureExemption> exemptions, final LocalDate today) {
        return check(projectRoot, repository, store, keyring, exemptions, today, null, List.of());
    }

    /**
     * @param keyring        the data of the keyring of the organization, or null
     * @param maxKeyAgeDays  how old (in days) the data of a key in the key store may be, or null for no limit; the keyring of the organization is not judged by this, the
     *                       organization keeps it
     */
    public static List<Entry> check(final Path projectRoot, final Path repository, final KeyStore store, final byte[] keyring,
                                    final List<SignatureExemption> exemptions, final LocalDate today, final Integer maxKeyAgeDays) {
        return check(projectRoot, repository, store, keyring, exemptions, today, maxKeyAgeDays, List.of());
    }

    public static List<Entry> check(final Path projectRoot, final Path repository, final KeyStore store, final byte[] keyring,
                                    final List<SignatureExemption> exemptions, final LocalDate today, final Integer maxKeyAgeDays, final List<LockedPin> policyPins) {
        return check(projectRoot, repository, store, keyring, exemptions, today, maxKeyAgeDays, policyPins, java.util.Set.of());
    }

    /**
     * @param policyPins  the keys that the policy pins for groups, in addition to the pins of {@code nabu.lock}
     * @param revokedKeys the primary keys (full fingerprints, lower case) that the organization has withdrawn its trust from: a signature by one of them does not count
     */
    public static List<Entry> check(final Path projectRoot, final Path repository, final KeyStore store, final byte[] keyring,
                                    final List<SignatureExemption> exemptions, final LocalDate today, final Integer maxKeyAgeDays, final List<LockedPin> policyPins,
                                    final java.util.Set<String> revokedKeys) {
        final var lock = projectRoot.resolve("nabu.lock");
        if (!Files.isRegularFile(lock)) {
            return List.of();
        }
        final var repo = repository.toAbsolutePath().normalize();
        final Map<String, Entry> entries = new LinkedHashMap<>();
        final List<LockedPin> pins;
        try {
            final var all = new ArrayList<>(LockReader.readPins(lock));
            policyPins.stream().filter(p -> !all.contains(p)).forEach(all::add);
            pins = all;
            final var modules = LockReader.read(lock);
            final var usedByTheBuild = new java.util.HashSet<String>();
            for (final var module : modules) {
                if (!module.name().endsWith(":junit-console")) {
                    module.artifacts().forEach(a -> usedByTheBuild.add(a.purl()));
                }
            }
            for (final var module : modules) {
                for (final var a : module.artifacts()) {
                    if (!entries.containsKey(a.purl())) {
                        final var entry = checkOne(a, repo, pins, store, keyring, exemptions, today, maxKeyAgeDays, revokedKeys);
                        entries.put(a.purl(), entry.state() == State.UNKNOWN && !usedByTheBuild.contains(a.purl())
                                ? new Entry(a.purl(), a.groupId(), State.NOT_USED, State.NOT_USED, "only for running tests and not fetched by this build (" + entry.detail() + ")", null, null)
                                : entry);
                    }
                }
            }
        } catch (final SbomException e) {
            throw new SupplyException(e.getMessage());
        }
        return new ArrayList<>(entries.values());
    }

    private static Entry checkOne(final LockedArtifact a, final Path repo, final List<LockedPin> allPins, final KeyStore store, final byte[] keyring,
                                  final List<SignatureExemption> exemptions, final LocalDate today, final Integer maxKeyAgeDays, final java.util.Set<String> revokedKeys) {
        final var file = SignatureReport.fileOf(repo, a);
        if (file == null) {
            return entry(a, State.UNKNOWN, "the file is not in " + repo + " (not fetched, or fetched somewhere else)");
        }
        final String actual;
        try {
            actual = io.github.potjerodekool.nabu.security.supply.Signatures.sha256(file);
        } catch (final IOException | RuntimeException e) {
            return entry(a, State.UNKNOWN, "the file cannot be read: " + e.getMessage());
        }
        if (!actual.equals(a.sha256())) {
            return entry(a, State.BAD, "the file in " + repo + " is not the file of nabu.lock (other SHA-256); a signature of another file proves nothing");
        }
        final var name = file.getFileName().toString();
        final var signature = file.resolveSibling(name + ".asc");
        if (!Files.isRegularFile(signature)) {
            if (Files.isRegularFile(file.resolveSibling(name + ".asc.none"))) {
                return excepted(a, State.UNSIGNED, "the repository has no signature for it", exemptions, today);
            }
            return entry(a, State.UNKNOWN, "no signature was looked for (cached before the build kept signatures, or fetched offline)");
        }
        final var pins = allPins.stream().filter(p -> p.group().equals(a.groupId())).toList();
        if (pins.isEmpty()) {
            return excepted(a, State.NOT_PINNED, "the group " + a.groupId() + " has no pinned key; to pin one: nabu security deps keys fetch <fingerprint>, then pin " + a.groupId() + " <fingerprint>",
                    exemptions, today);
        }
        PgpVerifier.Result worst = null;
        String stale = null;
        final var missing = new ArrayList<String>();
        for (final var pin : pins) {
            if (revokedKeys.contains(pin.fingerprint())) {
                worst = new PgpVerifier.Result(PgpVerifier.Status.KEY_REVOKED, "the key " + pin.fingerprint() + " is on the revocation list of the organization (dependencies.revoked-keys, revoked-keys-file or revoked-keys-url): "
                        + "a signature by it counts for nothing, whatever the key data in the key store says", pin.fingerprint(), null);
                continue;
            }
            final var data = keyData(pin.fingerprint(), store, keyring);
            if (data == null) {
                missing.add(pin.fingerprint());
                continue;
            }
            final PgpVerifier.Result result;
            try {
                result = PgpVerifier.verify(file, signature, data, pin.fingerprint(), revoker -> keyData(revoker, store, keyring));
            } catch (final RuntimeException e) {
                worst = new PgpVerifier.Result(PgpVerifier.Status.MALFORMED, "the check failed: " + e.getClass().getSimpleName(), null, null);
                continue;
            }
            if (result.valid()) {
                final var age = ageInDays(pin.fingerprint(), store, today);
                if (maxKeyAgeDays != null && age != null && age > maxKeyAgeDays) {
                    stale = "the signature verifies, but the data of the key " + pin.fingerprint() + " was fetched " + age + " days ago (dependencies.key-max-age-days = " + maxKeyAgeDays
                            + "), and a revocation since then is not known to an offline build; run: nabu security deps keys refresh " + pin.fingerprint();
                    continue;
                }
                return new Entry(a.purl(), a.groupId(), State.VERIFIED, State.VERIFIED, "signed by " + result.fingerprint()
                        + (result.signedAt() == null ? "" : " at " + result.signedAt()), null, result.fingerprint());
            }
            worst = result;
        }
        if (stale != null) {
            return excepted(a, State.KEY_STALE, stale, exemptions, today);
        }
        if (worst != null) {
            return excepted(a, State.BAD, worst.status() + ": " + worst.message(), exemptions, today);
        }
        return excepted(a, State.KEY_MISSING, "the key " + String.join(", ", missing) + " is pinned for " + a.groupId() + " but is not in the key store; run: nabu security deps keys fetch "
                + missing.get(0), exemptions, today);
    }

    /** How many days ago the data of the key in the key store was fetched, or null if the key is not in the store (then it is from the keyring, or not there). */
    private static Long ageInDays(final String fingerprint, final KeyStore store, final LocalDate today) {
        try {
            final var fetched = store.fetchedAt(fingerprint);
            return fetched == null ? null : Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(fetched.atZone(java.time.ZoneOffset.UTC).toLocalDate(), today));
        } catch (final IOException e) {
            return null;
        }
    }

    /** Whether the data of this key is in the key store or the keyring, so that a signature can be checked against it. */
    public static boolean hasKey(final String fingerprint, final KeyStore store, final byte[] keyring) {
        return keyData(fingerprint, store, keyring) != null;
    }

    /** The data of the key from the key store, else from the keyring; null if neither has it. */
    private static byte[] keyData(final String fingerprint, final KeyStore store, final byte[] keyring) {
        try {
            final var stored = store.read(fingerprint);
            if (stored != null) {
                return stored;
            }
            if (keyring != null && PgpKeys.holds(keyring, fingerprint)) {
                return PgpKeys.extract(keyring, fingerprint);
            }
        } catch (final IOException | PgpKeyException e) {
            return null;
        }
        return null;
    }

    private static Entry entry(final LockedArtifact a, final State state, final String detail) {
        return new Entry(a.purl(), a.groupId(), state, state, detail, null, null);
    }

    /** The state, or EXCEPTED if an exception that still counts covers the artifact; one that has ended is said, and changes nothing. */
    private static Entry excepted(final LockedArtifact a, final State state, final String detail, final List<SignatureExemption> exemptions, final LocalDate today) {
        SignatureExemption ended = null;
        for (final var exemption : exemptions) {
            if (!exemption.covers(a.groupId(), a.artifactId())) {
                continue;
            }
            if (exemption.isActiveOn(today)) {
                return new Entry(a.purl(), a.groupId(), State.EXCEPTED, state, detail + " (exception of " + exemption.owner() + " until " + exemption.expires() + ": "
                        + exemption.reason() + ")", exemption.expires(), null);
            }
            ended = exemption;
        }
        return new Entry(a.purl(), a.groupId(), state, state, detail + (ended == null ? "" : " (the exception of " + ended.owner() + " ended on " + ended.expires() + ")"), null, null);
    }
}
