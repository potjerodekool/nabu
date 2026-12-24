package io.github.potjerodekool.nabu.security.pgp;

import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory;
import org.bouncycastle.openpgp.operator.PGPContentVerifierBuilderProvider;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Verifies a detached OpenPGP signature of a file against <b>one pinned key</b>. It is the only class of Nabu that uses Bouncy Castle.
 *
 * <p>The pin is the full fingerprint (40 hexadecimal characters) of the primary key. The signature counts only when
 * <ol>
 *   <li>the key data holds a key with that fingerprint, and the signature was made by that key or by one of its subkeys (a signature by any other key is
 *       {@link Status#NOT_PINNED}, however good it is);</li>
 *   <li>the key is what its self-signatures say: the key data comes from a keyserver and is not trusted, so a subkey counts only with a <b>binding
 *       signature that verifies against the primary key</b>, and the primary key needs a certification or direct-key signature of its own that verifies; the
 *       expiry, the key flags and the revocations are read from signatures that verify, never from ones that do not;</li>
 *   <li>the key was not revoked (any verified revocation counts: a "superseded" revocation, which OpenPGP does not use against older signatures, is refused too);</li>
 *   <li>the key was valid <b>when the signature was made</b>: not before its creation, not after its expiry. A key that expired <i>later</i> is fine. A
 *       signature made after an expiry that the key data shows is refused, also when the maintainer extended the key and the keyserver holds an old copy
 *       ({@code hamcrest 3.0}): the answer says to fetch the key again;</li>
 *   <li>if the key flags say anything, they allow signing; and</li>
 *   <li>the signature verifies over the bytes of the file.</li>
 * </ol>
 *
 * <p><b>Not checked:</b> the back-signature that a signing subkey carries (it matters only when one wants to refuse a subkey that someone else bound to a
 * key, and the pin is the primary key), a key with several certifications by other people (certifications by others are not used at all: trust is the pin),
 * and the lifetime of a signature (a signature can carry its own expiry; a repository signature has none that we know of). An algorithm that Bouncy Castle
 * does not know is {@link Status#MALFORMED}, never a pass.
 */
public final class PgpVerifier {

    /** The answer. Only {@link #VALID} is a pass. */
    public enum Status {
        /** The signature is good, by the pinned key or a subkey of it. */
        VALID,
        /** The signature, or the file, is not what it was made for: a changed byte, or another file's signature. */
        BAD_SIGNATURE,
        /** The signature or the key data cannot be read, or it is a kind of signature that is not used for a file, or the key lacks a self-signature that verifies. */
        MALFORMED,
        /** The key data does not hold the pinned key, or the signature was made by another key. */
        NOT_PINNED,
        /** The key was revoked. */
        KEY_REVOKED,
        /** The key did not exist yet, or had expired, when the signature was made. */
        KEY_NOT_VALID_AT_SIGNING,
        /** The key flags of the key do not allow signing. */
        KEY_CANNOT_SIGN
    }

    /**
     * @param status      the answer
     * @param message     one line for a person; never holds a key or a file's content
     * @param fingerprint the fingerprint of the primary key (lower case hexadecimal), or null if no key could be told
     * @param signedAt    when the signature says it was made, or null
     */
    public record Result(Status status, String message, String fingerprint, Instant signedAt) {

        public boolean valid() {
            return status == Status.VALID;
        }
    }

    private static final PGPContentVerifierBuilderProvider PROVIDER = new JcaPGPContentVerifierBuilderProvider();

    private PgpVerifier() {
    }

    /** The fingerprint as it is compared: lower case, without spaces. {@code null} if it is not 40 hexadecimal characters (a version 4 key). */
    public static String normalizeFingerprint(final String fingerprint) {
        if (fingerprint == null) {
            return null;
        }
        final var normal = fingerprint.replace(" ", "").toLowerCase(Locale.ROOT);
        return normal.matches("[0-9a-f]{40}") ? normal : null;
    }

    /**
     * @param file              the file that was signed
     * @param signature         the detached signature (armored, {@code PGP SIGNATURE} or {@code PGP MESSAGE}, or binary)
     * @param keyData           the public key (armored or binary), as it was fetched
     * @param pinnedFingerprint the fingerprint of the primary key that is trusted for this file
     */
    public static Result verify(final Path file, final Path signature, final byte[] keyData, final String pinnedFingerprint) {
        final var pin = normalizeFingerprint(pinnedFingerprint);
        if (pin == null) {
            return new Result(Status.MALFORMED, "the pinned fingerprint is not 40 hexadecimal characters", null, null);
        }
        try {
            return verifyChecked(file, signature, keyData, pin);
        } catch (final PGPException | IOException | RuntimeException e) {
            // never e.getMessage() of an unknown source in full: keep it to the kind
            return new Result(Status.MALFORMED, "cannot be verified: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + oneLine(e.getMessage())), null, null);
        }
    }

    private static Result verifyChecked(final Path file, final Path signatureFile, final byte[] keyData, final String pin)
            throws PGPException, IOException {
        final List<PGPSignature> signatures = readSignatures(signatureFile);
        if (signatures.isEmpty()) {
            return new Result(Status.MALFORMED, "the file holds no signature", null, null);
        }
        final PGPPublicKeyRing ring = findRing(keyData, pin);
        if (ring == null) {
            return new Result(Status.NOT_PINNED, "the key data does not hold the pinned key " + pin, null, null);
        }
        final PGPPublicKey master = ring.getPublicKey();
        PGPSignature signature = null;
        PGPPublicKey signer = null;
        for (final PGPSignature candidate : signatures) {
            final var key = ring.getPublicKey(candidate.getKeyID());
            if (key != null) {
                signature = candidate;
                signer = key;
                break;
            }
        }
        if (signature == null) {
            return new Result(Status.NOT_PINNED, "the signature was made by key " + String.format("%016x", signatures.get(0).getKeyID())
                    + ", which is not part of the pinned key " + pin, pin, null);
        }
        final var signedAt = signature.getCreationTime().toInstant();
        if (signature.getSignatureType() != PGPSignature.BINARY_DOCUMENT) {
            return new Result(Status.MALFORMED, "the signature is not one of a file (type " + signature.getSignatureType() + ")", pin, signedAt);
        }

        // what the key is, from its own signatures that verify
        final var masterFacts = facts(master, null, master);
        if (!masterFacts.certified()) {
            return new Result(Status.MALFORMED, "the primary key has no certification or direct-key signature that verifies", pin, signedAt);
        }
        if (masterFacts.revoked()) {
            return new Result(Status.KEY_REVOKED, "the primary key " + pin + " was revoked", pin, signedAt);
        }
        final var signerFacts = signer == master ? masterFacts : facts(signer, master, master);
        if (signer != master && !signerFacts.certified()) {
            return new Result(Status.MALFORMED, "the subkey that signed has no binding signature that verifies against the primary key", pin, signedAt);
        }
        if (signerFacts.revoked()) {
            return new Result(Status.KEY_REVOKED, "the subkey " + String.format("%016x", signer.getKeyID()) + " was revoked", pin, signedAt);
        }
        for (final var key : List.of(master, signer)) {
            final var f = key == master ? masterFacts : signerFacts;
            final var created = key.getCreationTime().toInstant();
            if (signedAt.isBefore(created)) {
                return new Result(Status.KEY_NOT_VALID_AT_SIGNING, "the signature is older than the key (" + created + ")", pin, signedAt);
            }
            if (f.expirySeconds() > 0 && signedAt.isAfter(created.plusSeconds(f.expirySeconds()))) {
                return new Result(Status.KEY_NOT_VALID_AT_SIGNING, "the key had expired on " + created.plusSeconds(f.expirySeconds())
                        + " when the signature was made (" + signedAt + "); the key data may be old: fetch it again", pin, signedAt);
            }
        }
        if (signerFacts.flags() != -1 && (signerFacts.flags() & KeyFlags.SIGN_DATA) == 0) {
            return new Result(Status.KEY_CANNOT_SIGN, "the key flags of the signing key do not allow signing", pin, signedAt);
        }

        signature.init(PROVIDER, signer);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            final byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                signature.update(buffer, 0, n);
            }
        }
        if (!signature.verify()) {
            return new Result(Status.BAD_SIGNATURE, "the signature does not match the file", pin, signedAt);
        }
        return new Result(Status.VALID, "signed by " + pin + " (key " + String.format("%016x", signer.getKeyID()) + ") at " + signedAt, pin, signedAt);
    }

    /**
     * What the signatures that verify say about a key.
     *
     * @param certified     a certification (primary key) or binding signature (subkey) that verifies exists
     * @param revoked       a revocation that verifies exists
     * @param expirySeconds the validity from the newest signature that verifies and says one ({@code 0}: none)
     * @param flags         the key flags of the newest signature that verifies and says them ({@code -1}: none said)
     */
    private record Facts(boolean certified, boolean revoked, long expirySeconds, int flags) {
    }

    private static Facts facts(final PGPPublicKey key, final PGPPublicKey master, final PGPPublicKey certifier) throws PGPException {
        final var good = new ArrayList<PGPSignature>();
        boolean revoked = false;
        if (key == certifier) {
            // the primary key: certifications of its user ids and direct-key signatures, all by itself
            final Iterator<String> ids = key.getUserIDs();
            while (ids.hasNext()) {
                final String id = ids.next();
                final Iterator<PGPSignature> sigs = key.getSignaturesForID(id);
                while (sigs != null && sigs.hasNext()) {
                    final PGPSignature s = sigs.next();
                    if (s.getKeyID() == key.getKeyID() && isCertification(s.getSignatureType()) && verifies(s, key, () -> s.verifyCertification(id, key))) {
                        good.add(s);
                    }
                }
            }
            final Iterator<PGPSignature> direct = key.getSignaturesOfType(PGPSignature.DIRECT_KEY);
            while (direct.hasNext()) {
                final PGPSignature s = direct.next();
                if (s.getKeyID() == key.getKeyID() && verifies(s, key, () -> s.verifyCertification(key))) {
                    good.add(s);
                }
            }
            final Iterator<PGPSignature> revocations = key.getSignaturesOfType(PGPSignature.KEY_REVOCATION);
            while (revocations.hasNext()) {
                final PGPSignature s = revocations.next();
                if (s.getKeyID() == key.getKeyID() && verifies(s, key, () -> s.verifyCertification(key))) {
                    revoked = true;
                }
            }
        } else {
            final Iterator<PGPSignature> bindings = key.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
            while (bindings.hasNext()) {
                final PGPSignature s = bindings.next();
                if (s.getKeyID() == master.getKeyID() && verifies(s, master, () -> s.verifyCertification(master, key))) {
                    good.add(s);
                }
            }
            final Iterator<PGPSignature> revocations = key.getSignaturesOfType(PGPSignature.SUBKEY_REVOCATION);
            while (revocations.hasNext()) {
                final PGPSignature s = revocations.next();
                if (s.getKeyID() == master.getKeyID() && verifies(s, master, () -> s.verifyCertification(master, key))) {
                    revoked = true;
                }
            }
        }
        long expiry = 0;
        int flags = -1;
        PGPSignature newestExpiry = null;
        PGPSignature newestFlags = null;
        for (final PGPSignature s : good) {
            final var hashed = s.getHashedSubPackets();
            if (hashed == null) {
                continue;
            }
            if (hashed.getKeyExpirationTime() >= 0 && hashed.hasSubpacket(org.bouncycastle.bcpg.SignatureSubpacketTags.KEY_EXPIRE_TIME)
                    && (newestExpiry == null || s.getCreationTime().after(newestExpiry.getCreationTime()))) {
                newestExpiry = s;
                expiry = hashed.getKeyExpirationTime();
            }
            if (hashed.hasSubpacket(org.bouncycastle.bcpg.SignatureSubpacketTags.KEY_FLAGS)
                    && (newestFlags == null || s.getCreationTime().after(newestFlags.getCreationTime()))) {
                newestFlags = s;
                flags = hashed.getKeyFlags();
            }
        }
        return new Facts(!good.isEmpty(), revoked, expiry, flags);
    }

    private static boolean isCertification(final int type) {
        return type == PGPSignature.DEFAULT_CERTIFICATION || type == PGPSignature.NO_CERTIFICATION
                || type == PGPSignature.CASUAL_CERTIFICATION || type == PGPSignature.POSITIVE_CERTIFICATION;
    }

    /** One check that may throw: a signature that cannot be checked does not verify. */
    private interface Check {
        boolean run() throws PGPException;
    }

    private static boolean verifies(final PGPSignature signature, final PGPPublicKey certifier, final Check check) {
        try {
            signature.init(PROVIDER, certifier);
            return check.run();
        } catch (final PGPException | RuntimeException e) {
            return false;
        }
    }

    private static List<PGPSignature> readSignatures(final Path file) throws IOException {
        final var result = new ArrayList<PGPSignature>();
        try (InputStream in = PGPUtil.getDecoderStream(new BufferedInputStream(Files.newInputStream(file)))) {
            final var factory = new JcaPGPObjectFactory(in);
            Object o;
            while ((o = factory.nextObject()) != null) {
                if (o instanceof PGPSignatureList list) {
                    list.forEach(result::add);
                } else {
                    throw new IOException("the signature file holds something else than a signature (" + o.getClass().getSimpleName() + ")");
                }
            }
        }
        return result;
    }

    private static PGPPublicKeyRing findRing(final byte[] keyData, final String pin) throws IOException, PGPException {
        try (InputStream in = PGPUtil.getDecoderStream(new java.io.ByteArrayInputStream(keyData))) {
            final var rings = new PGPPublicKeyRingCollection(in, new JcaKeyFingerprintCalculator());
            final Iterator<PGPPublicKeyRing> all = rings.getKeyRings();
            while (all.hasNext()) {
                final PGPPublicKeyRing ring = all.next();
                if (HexFormat.of().formatHex(ring.getPublicKey().getFingerprint()).equals(pin)) {
                    return ring;
                }
            }
        }
        return null;
    }

    private static String oneLine(final String text) {
        final var line = text.lines().findFirst().orElse("");
        return line.length() > 200 ? line.substring(0, 200) : line;
    }
}
