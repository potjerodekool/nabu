package io.github.potjerodekool.nabu.security.pgp;

import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.PGPContentVerifierBuilderProvider;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;

import java.util.ArrayList;
import java.util.Iterator;

/**
 * What the self-signatures of a key say, read only from signatures that <b>verify</b> against the primary key: key data comes from a keyserver and is
 * not trusted. Used by {@link PgpVerifier} and {@link PgpKeys}.
 */
final class KeyFacts {

    private static final PGPContentVerifierBuilderProvider PROVIDER = new JcaPGPContentVerifierBuilderProvider();

    private KeyFacts() {
    }

    /**
     * What the signatures that verify say about a key.
     *
     * @param certified     a certification (primary key) or binding signature (subkey) that verifies exists
     * @param revoked       a revocation that verifies exists, or one by a designated revoker (see {@code designatedRevoker})
     * @param expirySeconds the validity from the newest signature that verifies and says one ({@code 0}: none)
     * @param flags         the key flags of the newest signature that verifies and says them ({@code -1}: none said)
     * @param designatedRevoker the fingerprint (40 lower case hexadecimal characters) of a designated revoker whose revocation is in the key data, or null. The key names its
     *                      revokers itself, in a signature that verifies, but the revocation signature is by another key, which is not in this key data and so cannot be checked
     *                      here unless the caller gives the key of the revoker: it counts as a revocation (see {@link PgpVerifier}), and {@code revoked} is true.
     * @param designatedVerified the revocation signature of the designated revoker was checked against the key of the revoker, and holds. A revocation by a revoker whose key is
     *                      given but that does not hold is not a revocation: it is ignored.
     * @param designatedNote what is odd about the key of a revoker whose revocation holds (its own key is revoked, or had expired when it signed), or null. It changes nothing about the
     *                      outcome: the revocation counts, since a revoker that cannot be trusted any more can only make a key unusable, never trusted, so the safe side is to count it; the note is
     *                      there for the person who has to decide whether the revocation is genuine.
     */
    record Facts(boolean certified, boolean revoked, long expirySeconds, int flags, String designatedRevoker, boolean designatedVerified, String designatedNote) {
    }

    static Facts of(final PGPPublicKey key, final PGPPublicKey master) throws PGPException {
        return of(key, master, fingerprint -> null);
    }

    /** As {@link #of(PGPPublicKey, PGPPublicKey)}; {@code revokers} gives the primary key of a designated revoker by its fingerprint (40 lower case hexadecimal characters), or null if it is not known. */
    static Facts of(final PGPPublicKey key, final PGPPublicKey master, final java.util.function.Function<String, PGPPublicKey> revokers) throws PGPException {
        final var good = new ArrayList<PGPSignature>();
        boolean revoked = false;
        final var foreignRevocations = new ArrayList<PGPSignature>();
        if (key == master) {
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
                if (s.getKeyID() == key.getKeyID()) {
                    if (verifies(s, key, () -> s.verifyCertification(key))) {
                        revoked = true;
                    }
                } else {
                    foreignRevocations.add(s);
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
        String designated = null;
        boolean designatedVerified = false;
        String designatedNote = null;
        if (key == master && !foreignRevocations.isEmpty()) {
            final var found = designatedRevocation(key, good, foreignRevocations, revokers);
            designated = found == null ? null : found.fingerprint();
            designatedVerified = found != null && found.verified();
            designatedNote = found == null ? null : found.note();
            revoked = revoked || designated != null;
        }
        return new Facts(!good.isEmpty(), revoked, expiry, flags, designated, designatedVerified, designatedNote);
    }

    /**
     * The fingerprint of the designated revoker of a revocation in {@code revocations}, or null. A revoker is named by the key itself, in the {@code Revocation Key} subpacket of a
     * signature that verifies (the class must have the bit {@code 0x80}); a revocation counts if its issuer is one of them. The revocation signature itself is checked if the key of the revoker
     * is known (a signature that does not hold is ignored); without that key it cannot be, which is the safe side to be wrong on: the key is treated as revoked.
     */
    private record Designated(String fingerprint, boolean verified, String note) {
    }

    private static Designated designatedRevocation(final PGPPublicKey target, final java.util.List<PGPSignature> good, final java.util.List<PGPSignature> revocations,
                                                   final java.util.function.Function<String, PGPPublicKey> revokers) {
        Designated unverified = null;
        for (final var s : good) {
            final var hashed = s.getHashedSubPackets();
            if (hashed == null) {
                continue;
            }
            for (final var revoker : hashed.getRevocationKeys()) {
                if ((revoker.getSignatureClass() & 0x80) == 0 || revoker.getFingerprint() == null || revoker.getFingerprint().length < 8) {
                    continue;
                }
                final var fingerprint = revoker.getFingerprint();
                long keyId = 0;
                for (int i = fingerprint.length - 8; i < fingerprint.length; i++) {
                    keyId = (keyId << 8) | (fingerprint[i] & 0xff);
                }
                for (final var revocation : revocations) {
                    final var stated = revocation.getHashedSubPackets() == null ? null : revocation.getHashedSubPackets().getIssuerFingerprint();
                    final boolean sameIssuer = revocation.getKeyID() == keyId
                            && (stated == null || java.util.Arrays.equals(stated.getFingerprint(), fingerprint));
                    if (!sameIssuer) {
                        continue;
                    }
                    final var hex = java.util.HexFormat.of().formatHex(fingerprint);
                    final var revokerKey = revokers.apply(hex);
                    if (revokerKey == null) {
                        unverified = new Designated(hex, false, null);   // its key is not known: the safe side to be wrong on
                    } else if (verifies(revocation, revokerKey, () -> revocation.verifyCertification(target))) {
                        return new Designated(hex, true, stateOf(revokerKey, revocation));
                    }
                    // its key is known and the signature does not hold: not made by the revoker, so it is nothing
                }
            }
        }
        return unverified;
    }

    /** What is odd about the key of a revoker at the moment it signed {@code revocation}: its own revocation, or an expiry that had passed. Null if nothing is. */
    private static String stateOf(final PGPPublicKey revoker, final PGPSignature revocation) {
        try {
            final var facts = of(revoker, revoker);
            if (facts.revoked()) {
                return "the key of the revoker is itself revoked";
            }
            if (facts.expirySeconds() > 0 && revocation.getCreationTime().toInstant().isAfter(revoker.getCreationTime().toInstant().plusSeconds(facts.expirySeconds()))) {
                return "the key of the revoker had expired when it signed the revocation";
            }
        } catch (final PGPException | RuntimeException e) {
            return null;
        }
        return null;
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
}
