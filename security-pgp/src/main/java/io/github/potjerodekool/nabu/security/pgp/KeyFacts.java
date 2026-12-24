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
     * @param revoked       a revocation that verifies exists
     * @param expirySeconds the validity from the newest signature that verifies and says one ({@code 0}: none)
     * @param flags         the key flags of the newest signature that verifies and says them ({@code -1}: none said)
     */
    record Facts(boolean certified, boolean revoked, long expirySeconds, int flags) {
    }

    static Facts of(final PGPPublicKey key, final PGPPublicKey master) throws PGPException {
        final var good = new ArrayList<PGPSignature>();
        boolean revoked = false;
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
}
