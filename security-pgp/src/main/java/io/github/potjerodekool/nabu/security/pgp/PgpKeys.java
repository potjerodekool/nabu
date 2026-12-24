package io.github.potjerodekool.nabu.security.pgp;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

/**
 * What a public key is, for a person who must decide whether to pin it, and the key data cut down to the one key. Nothing here trusts the data: the
 * expiry, the revocations and the binding of subkeys are read only from self-signatures that verify (see {@link KeyFacts}).
 */
public final class PgpKeys {

    /**
     * @param keyId    the 16 hexadecimal characters of the key id
     * @param algorithm e.g. {@code RSA}
     * @param bits     the strength, 0 if unknown
     * @param created  when the key was made
     * @param expires  when it expires according to its newest verifying signature, or null
     * @param canSign  whether its key flags allow signing (or say nothing)
     * @param revoked  a revocation that verifies exists
     * @param bound    a binding signature of the primary key that verifies exists
     */
    public record SubKey(String keyId, String algorithm, int bits, Instant created, Instant expires, boolean canSign, boolean revoked, boolean bound) {
    }

    /**
     * @param fingerprint the full fingerprint of the primary key, lower case
     * @param userIds     the user ids, as the key says them (anyone can write anything there: they are not an identity)
     * @param certified   a certification or direct-key signature of the key itself that verifies exists; without one the key data is not usable
     * @param expires     when the primary key expires according to its newest verifying signature, or null
     */
    public record Info(String fingerprint, List<String> userIds, String algorithm, int bits, Instant created, Instant expires, boolean certified,
                       boolean revoked, List<SubKey> subKeys) {
    }

    private PgpKeys() {
    }

    /** What the key with this fingerprint is; {@link PgpKeyException} if the data holds no such key or cannot be read. */
    public static Info describe(final byte[] keyData, final String fingerprint) {
        final var ring = ring(keyData, fingerprint);
        try {
            final PGPPublicKey master = ring.getPublicKey();
            final var masterFacts = KeyFacts.of(master, master);
            final var users = new ArrayList<String>();
            master.getUserIDs().forEachRemaining(users::add);
            final var subs = new ArrayList<SubKey>();
            final Iterator<PGPPublicKey> keys = ring.getPublicKeys();
            keys.next();
            while (keys.hasNext()) {
                final PGPPublicKey sub = keys.next();
                final var f = KeyFacts.of(sub, master);
                subs.add(new SubKey(String.format("%016x", sub.getKeyID()), algorithm(sub.getAlgorithm()), sub.getBitStrength(), sub.getCreationTime().toInstant(),
                        expiry(sub, f), f.flags() == -1 || (f.flags() & KeyFlags.SIGN_DATA) != 0, f.revoked(), f.certified()));
            }
            return new Info(PgpVerifier.normalizeFingerprint(fingerprint), List.copyOf(users), algorithm(master.getAlgorithm()), master.getBitStrength(), master.getCreationTime().toInstant(),
                    expiry(master, masterFacts), masterFacts.certified(), masterFacts.revoked(), List.copyOf(subs));
        } catch (final PGPException | RuntimeException e) {
            throw new PgpKeyException("the key data cannot be read: " + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * The data of just this key (its primary key, subkeys and signatures), armored, from key data that may hold more; what is kept is exactly what
     * came in, nothing is added or trusted. {@link PgpKeyException} if the data holds no key with this fingerprint.
     */
    public static byte[] extract(final byte[] keyData, final String fingerprint) {
        final var ring = ring(keyData, fingerprint);
        try {
            final var out = new ByteArrayOutputStream();
            try (var armor = new ArmoredOutputStream(out)) {
                ring.encode(armor);
            }
            return out.toByteArray();
        } catch (final IOException | RuntimeException e) {
            throw new PgpKeyException("the key data cannot be written: " + e.getClass().getSimpleName(), e);
        }
    }

    /** Whether the data holds a key with this fingerprint as its primary key. */
    public static boolean holds(final byte[] keyData, final String fingerprint) {
        try {
            return ring(keyData, fingerprint) != null;
        } catch (final PgpKeyException e) {
            return false;
        }
    }

    private static PGPPublicKeyRing ring(final byte[] keyData, final String fingerprint) {
        final var pin = PgpVerifier.normalizeFingerprint(fingerprint);
        if (pin == null) {
            throw new PgpKeyException("not a full fingerprint (40 hexadecimal characters)");
        }
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(keyData))) {
            final var rings = new PGPPublicKeyRingCollection(in, new JcaKeyFingerprintCalculator());
            final Iterator<PGPPublicKeyRing> all = rings.getKeyRings();
            while (all.hasNext()) {
                final PGPPublicKeyRing ring = all.next();
                if (HexFormat.of().formatHex(ring.getPublicKey().getFingerprint()).equals(pin)) {
                    return ring;
                }
            }
        } catch (final IOException | PGPException | RuntimeException e) {
            throw new PgpKeyException("the key data cannot be read: " + e.getClass().getSimpleName(), e);
        }
        throw new PgpKeyException("the data holds no key with the fingerprint " + pin);
    }

    private static Instant expiry(final PGPPublicKey key, final KeyFacts.Facts facts) {
        return facts.expirySeconds() > 0 ? key.getCreationTime().toInstant().plusSeconds(facts.expirySeconds()) : null;
    }

    private static String algorithm(final int tag) {
        return switch (tag) {
            case PublicKeyAlgorithmTags.RSA_GENERAL, PublicKeyAlgorithmTags.RSA_ENCRYPT, PublicKeyAlgorithmTags.RSA_SIGN -> "RSA";
            case PublicKeyAlgorithmTags.DSA -> "DSA";
            case PublicKeyAlgorithmTags.ELGAMAL_ENCRYPT, PublicKeyAlgorithmTags.ELGAMAL_GENERAL -> "ElGamal";
            case PublicKeyAlgorithmTags.ECDH -> "ECDH";
            case PublicKeyAlgorithmTags.ECDSA -> "ECDSA";
            case PublicKeyAlgorithmTags.EDDSA_LEGACY -> "EdDSA";
            case PublicKeyAlgorithmTags.Ed25519 -> "Ed25519";
            case PublicKeyAlgorithmTags.Ed448 -> "Ed448";
            default -> "algorithm " + tag;
        };
    }
}
