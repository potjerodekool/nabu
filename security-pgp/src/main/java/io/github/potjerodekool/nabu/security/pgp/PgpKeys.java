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

    /**
     * The stored key with the revocation of an answer that holds no key: keyserver.ubuntu.com answers for some revoked keys with the revocation signature alone. Only a revocation
     * that the key itself made, and that verifies against the stored key, counts; null when the answer has no such thing or the stored key is already revoked.
     */
    public static byte[] withRevocation(final byte[] stored, final byte[] answer, final String fingerprint) {
        final var ring = ring(stored, fingerprint);
        final PGPPublicKey master = ring.getPublicKey();
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(answer))) {
            if (KeyFacts.of(master, master).revoked()) {
                return null;
            }
            final var factory = new org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory(in);
            for (var object = factory.nextObject(); object != null; object = factory.nextObject()) {
                if (!(object instanceof org.bouncycastle.openpgp.PGPSignatureList list)) {
                    continue;
                }
                for (final var signature : list) {
                    if (signature.getSignatureType() != org.bouncycastle.openpgp.PGPSignature.KEY_REVOCATION || signature.getKeyID() != master.getKeyID()) {
                        continue;
                    }
                    final var revoked = PGPPublicKey.addCertification(master, signature);
                    if (KeyFacts.of(revoked, revoked).revoked()) {
                        return extract(encoded(PGPPublicKeyRing.insertPublicKey(ring, revoked)), fingerprint);
                    }
                }
            }
        } catch (final IOException | PGPException | RuntimeException e) {
            return null;
        }
        return null;
    }

    /**
     * Whether the data says it revokes the key with this fingerprint, going by the key id. Only a claim: without the key nothing can be checked, so this is for a message.
     */
    public static boolean claimsRevocation(final byte[] data, final String fingerprint) {
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(data))) {
            final var object = new org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory(in).nextObject();
            if (object instanceof org.bouncycastle.openpgp.PGPSignatureList list) {
                for (final var signature : list) {
                    if (signature.getSignatureType() == org.bouncycastle.openpgp.PGPSignature.KEY_REVOCATION
                            && fingerprint.toLowerCase(java.util.Locale.ROOT).endsWith(String.format("%016x", signature.getKeyID()))) {
                        return true;
                    }
                }
            }
            return false;
        } catch (final IOException | RuntimeException e) {
            return false;
        }
    }

    private static byte[] encoded(final PGPPublicKeyRing ring) throws IOException {
        return ring.getEncoded();
    }

    /**
     * Who a detached signature says it was made by.
     *
     * @param keyId       the 16 hexadecimal characters of the key id of the signing key (a subkey or the primary key)
     * @param fingerprint the full fingerprint of the signing key if the signature says it (an issuer fingerprint subpacket), else null
     */
    public record Issuer(String keyId, String fingerprint) {
    }

    /**
     * The issuer that a signature file claims. This is only a claim of whoever made the file: it says which key to look for, it proves nothing, and a person must get the
     * fingerprint from a source they trust before pinning. Null if the file holds no signature.
     */
    public static Issuer issuerOf(final java.nio.file.Path signatureFile) {
        try (InputStream in = PGPUtil.getDecoderStream(new java.io.BufferedInputStream(java.nio.file.Files.newInputStream(signatureFile)))) {
            Object o = new org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory(in).nextObject();
            if (o instanceof org.bouncycastle.openpgp.PGPCompressedData data) {
                o = new org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory(data.getDataStream()).nextObject();
            }
            if (!(o instanceof org.bouncycastle.openpgp.PGPSignatureList list) || list.isEmpty()) {
                return null;
            }
            final var signature = list.get(0);
            String fingerprint = null;
            final var hashed = signature.getHashedSubPackets();
            final var issuer = hashed == null ? null : hashed.getIssuerFingerprint();
            if (issuer != null && issuer.getFingerprint() != null && issuer.getFingerprint().length == 20) {
                fingerprint = HexFormat.of().formatHex(issuer.getFingerprint());
            }
            return new Issuer(String.format("%016x", signature.getKeyID()), fingerprint);
        } catch (final IOException | PGPException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The full fingerprint of the primary key of the key in this data that has this key id (or this fingerprint) as its primary key or one of its subkeys, or null if the data
     * has no such key. A pin is always the primary key.
     */
    public static String primaryOf(final byte[] keyData, final String keyIdOrFingerprint) {
        final var wanted = keyIdOrFingerprint.toLowerCase(java.util.Locale.ROOT);
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(keyData))) {
            final var rings = new PGPPublicKeyRingCollection(in, new JcaKeyFingerprintCalculator());
            final Iterator<PGPPublicKeyRing> all = rings.getKeyRings();
            while (all.hasNext()) {
                final PGPPublicKeyRing ring = all.next();
                final Iterator<PGPPublicKey> keys = ring.getPublicKeys();
                while (keys.hasNext()) {
                    final PGPPublicKey key = keys.next();
                    if (String.format("%016x", key.getKeyID()).equals(wanted) || HexFormat.of().formatHex(key.getFingerprint()).equals(wanted)) {
                        return HexFormat.of().formatHex(ring.getPublicKey().getFingerprint());
                    }
                }
            }
        } catch (final IOException | PGPException | RuntimeException e) {
            return null;
        }
        return null;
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
