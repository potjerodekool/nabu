package io.github.potjerodekool.nabu.security.supply;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;

import java.io.ByteArrayOutputStream;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;

/** Keys that are made for a test, which sign things: what no real key can do here. */
public final class TestPgp {

    /** A key that signs, with the data of its public key (armored) and its full fingerprint. */
    public record Signer(String fingerprint, byte[] publicKey, PGPSecretKeyRing secret) {

        /** The revocation of this key by itself, as a keyserver can answer it: the signature alone, without the key. */
        public byte[] revocation() {
            try {
                final var master = secret.getSecretKey().getPublicKey();
                final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), master);
                generator.init(PGPSignature.KEY_REVOCATION, secret.getSecretKey().extractPrivateKey(null));
                final var out = new ByteArrayOutputStream();
                try (var armor = new ArmoredOutputStream(out)) {
                    generator.generateCertification(master).encode(armor);
                }
                return out.toByteArray();
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** A detached, armored signature of {@code content}, made at {@code at}. */
        public byte[] sign(final byte[] content, final Instant at) {
            try {
                final var master = secret.getSecretKey().getPublicKey();
                final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), master);
                generator.init(PGPSignature.BINARY_DOCUMENT, secret.getSecretKey().extractPrivateKey(null));
                final var packets = new PGPSignatureSubpacketGenerator();
                packets.setSignatureCreationTime(false, Date.from(at));
                generator.setHashedSubpackets(packets.generate());
                generator.update(content);
                final var out = new ByteArrayOutputStream();
                try (var armor = new ArmoredOutputStream(out)) {
                    generator.generate().encode(armor);
                }
                return out.toByteArray();
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private TestPgp() {
    }

    /** A new key (RSA 2048, made on 2024-01-01), good for signing, without an expiry. */
    public static Signer generate() {
        try {
            final var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            final PGPKeyPair pair = new JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, generator.generateKeyPair(), Date.from(Instant.parse("2024-01-01T00:00:00Z")));
            final var packets = new PGPSignatureSubpacketGenerator();
            packets.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
            final PGPDigestCalculator sha1 = new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
            final var ringGenerator = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, pair, "Security <security@example.com>", sha1, packets.generate(), null,
                    new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), null);
            final var ring = ringGenerator.generatePublicKeyRing();
            final var out = new ByteArrayOutputStream();
            try (var armor = new ArmoredOutputStream(out)) {
                ring.encode(armor);
            }
            return new Signer(HexFormat.of().formatHex(ring.getPublicKey().getFingerprint()), out.toByteArray(), ringGenerator.generateSecretKeyRing());
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
