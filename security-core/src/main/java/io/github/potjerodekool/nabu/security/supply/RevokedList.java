package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.pgp.PgpVerifier;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.RevokedKeysFile;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;

/**
 * The revocation list of the organization that Nabu fetches: {@code dependencies.revoked-keys-url}, a text file in the format of {@link RevokedKeysFile} with a detached OpenPGP
 * signature at the same address plus {@code .asc}, which must be made by the key {@code dependencies.revoked-keys-signer}.
 * <p>
 * A build is offline, so the list is fetched by {@code nabu security deps keys revocations} and kept in {@code <nabu home>/revoked-keys/}. What a build uses is that copy, checked
 * <b>again</b> against the signature each time. Three things keep it honest: the signature (a list that is not signed by the key of the policy does not count and does not replace
 * the one that is there), the date of the signature (a list older than the one that is kept is refused, since an old list is the one without the newest revocations), and its age
 * ({@code dependencies.revoked-keys-max-age-days}: a list that was not refreshed for longer, or never fetched, makes the gate INCOMPLETE, never a pass).
 */
public final class RevokedList {

    private RevokedList() {
    }

    /** The keys of a list that was checked. */
    public record Fetched(Set<String> keys, Instant fetchedAt, Instant signedAt) {
    }

    private static Path list(final Path nabuHome, final String url) {
        try {
            final var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8)));
            return nabuHome.resolve("revoked-keys").resolve(hash.substring(0, 16) + ".txt");
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path signatureOf(final Path list) {
        return list.resolveSibling(list.getFileName() + ".asc");
    }

    /**
     * Every key that the policy has withdrawn its trust from: the list and the file in the policy, and, if {@code dependencies.revoked-keys-url} is set, the fetched list.
     *
     * @throws IllegalArgumentException if a part cannot be used, with what to do: the gate does not pass then, since without it a withdrawn key could still count
     */
    public static Set<String> all(final EffectivePolicy policy, final Path nabuHome, final Instant now) {
        final var policyKeys = RevokedKeysFile.all(policy);
        if (policy.revokedDependencyKeysUrl() == null) {
            return policyKeys;
        }
        final var all = new TreeSet<>(policyKeys);
        all.addAll(load(policy, nabuHome, now).keys());
        return Set.copyOf(all);
    }

    /** The kept list, checked again against its signature and its age. */
    static Fetched load(final EffectivePolicy policy, final Path nabuHome, final Instant now) {
        final var url = policy.revokedDependencyKeysUrl();
        final var signer = require(policy);
        final var file = list(nabuHome, url);
        final var signature = signatureOf(file);
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || !Files.isRegularFile(signature)) {
            throw new IllegalArgumentException("the revocation list " + url + " has not been fetched; run: nabu security deps keys revocations");
        }
        final Fetched kept = check(file, signature, signer, policy, nabuHome, "the kept copy of the revocation list " + url);
        final var age = Duration.between(kept.fetchedAt(), now);
        if (age.toDays() > policy.revokedDependencyKeysMaxAgeDays()) {
            throw new IllegalArgumentException("the revocation list " + url + " was fetched " + age.toDays() + " days ago (dependencies.revoked-keys-max-age-days = "
                    + policy.revokedDependencyKeysMaxAgeDays() + "); run: nabu security deps keys revocations");
        }
        return kept;
    }

    private static String require(final EffectivePolicy policy) {
        if (policy.revokedDependencyKeysSigner() == null) {
            throw new IllegalArgumentException("dependencies.revoked-keys-url needs dependencies.revoked-keys-signer: the full fingerprint of the key that signs the list");
        }
        return policy.revokedDependencyKeysSigner();
    }

    /** The data of the key of the signer, from the key store or else the keyring of the organization; null if neither has it. */
    private static byte[] signerKey(final String signer, final EffectivePolicy policy, final Path nabuHome) throws IOException {
        final var stored = new KeyStore(nabuHome).read(signer);
        if (stored != null) {
            return stored;
        }
        if (policy.dependencyKeyring() != null) {
            final var keyring = Files.readAllBytes(Path.of(policy.dependencyKeyring()));
            if (PgpKeys.holds(keyring, signer)) {
                return PgpKeys.extract(keyring, signer);
            }
        }
        return null;
    }

    private static Fetched check(final Path file, final Path signature, final String signer, final EffectivePolicy policy, final Path nabuHome, final String what) {
        try {
            final var key = signerKey(signer, policy, nabuHome);
            if (key == null) {
                throw new IllegalArgumentException(what + ": the key of the signer " + signer + " is not in the key store; run: nabu security deps keys fetch " + signer
                        + " (and compare the fingerprint with the one that the organization gave you)");
            }
            final var result = PgpVerifier.verify(file, signature, key, signer);
            if (!result.valid()) {
                throw new IllegalArgumentException(what + " is not signed by " + signer + ": " + result.status() + ": " + result.message());
            }
            return new Fetched(RevokedKeysFile.read(file), Files.getLastModifiedTime(file).toInstant(), result.signedAt());
        } catch (final IOException e) {
            throw new IllegalArgumentException(what + " cannot be read: " + e.getMessage());
        }
    }

    /**
     * Fetches the list and its signature, checks them, and keeps them if they are good and not older than what is kept.
     *
     * @return what was kept, and the keys that the previous copy did not have
     * @throws IllegalArgumentException if anything is wrong; what was kept before stays as it was
     */
    public static Result refresh(final EffectivePolicy policy, final Path nabuHome, final KeyServer transport, final Instant now) {
        final var url = policy.revokedDependencyKeysUrl();
        if (url == null) {
            throw new IllegalArgumentException("the policy has no dependencies.revoked-keys-url");
        }
        final var signer = require(policy);
        final var target = list(nabuHome, url);
        final var targetSignature = signatureOf(target);
        final var directory = target.getParent();
        final var tempList = directory.resolve(target.getFileName() + ".part");
        final var tempSignature = signatureOf(tempList);
        try {
            Files.createDirectories(directory);
            final byte[] data;
            final byte[] signature;
            try {
                data = transport.get(URI.create(url));
                signature = transport.get(URI.create(url + ".asc"));
            } catch (final IOException e) {
                throw new IllegalArgumentException("the revocation list " + url + " could not be fetched: " + e.getMessage());
            }
            Files.write(tempList, data);
            Files.write(tempSignature, signature);
            final var fetched = check(tempList, tempSignature, signer, policy, nabuHome, "the revocation list " + url);
            Set<String> before = Set.of();
            if (Files.isRegularFile(target) && Files.isRegularFile(targetSignature)) {
                try {
                    final var previous = check(target, targetSignature, signer, policy, nabuHome, "the kept copy");
                    before = previous.keys();
                    if (previous.signedAt() != null && fetched.signedAt() != null && fetched.signedAt().isBefore(previous.signedAt())) {
                        throw new IllegalArgumentException("the revocation list " + url + " was signed at " + fetched.signedAt() + ", before the one that you have (" + previous.signedAt()
                                + "): an older list is the one without the newest revocations, so it is not kept");
                    }
                } catch (final IllegalArgumentException e) {
                    if (e.getMessage().contains("before the one that you have")) {
                        throw e;
                    }
                    // the kept copy is no good (or not signed by this key): the fetched one replaces it
                }
            }
            Files.move(tempSignature, targetSignature, StandardCopyOption.REPLACE_EXISTING);
            Files.move(tempList, target, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.from(now));
            final var added = new TreeSet<>(fetched.keys());
            added.removeAll(before);
            return new Result(fetched.keys(), added, fetched.signedAt());
        } catch (final IOException e) {
            throw new IllegalArgumentException("the revocation list " + url + " could not be kept: " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(tempList);
                Files.deleteIfExists(tempSignature);
            } catch (final IOException ignored) {
                // a left-over .part file is harmless
            }
        }
    }

    /** @param keys all the keys of the list; @param added those that the copy before did not have; @param signedAt when the signature says it was made */
    public record Result(Set<String> keys, Set<String> added, Instant signedAt) {
    }
}
