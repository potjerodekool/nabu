package io.github.potjerodekool.nabu.security.pgp;

import io.github.potjerodekool.nabu.security.pgp.PgpVerifier.Status;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PgpVerifierTest {

    // The primary keys of the real files (see src/test/resources/real/README.md)
    private static final String JSPECIFY = "41cd49b4ef5876f9e9f691dabac30622339994c4";
    private static final String SLF4J = "60200ac4ae761f1614d6c46766d68daa073be985";
    private static final String ANDROID_JSON = "cc57399d74cd7e4768ed6fa4ca62973fbf0451c0";
    private static final String COMMONS_LOGGING = "f4dd59c90148bdc52beb90a4530aa5f25c25011f";
    private static final String HAMCREST = "e3a9f95079e84ce201f7cf60bede11eaf1164480";

    @TempDir
    Path dir;

    private static Path real(final String name) throws Exception {
        return Path.of(PgpVerifierTest.class.getResource("/real/" + name).toURI());
    }

    private static byte[] bytes(final String name) throws Exception {
        return Files.readAllBytes(real(name));
    }

    // Real signatures of Maven Central

    @Test
    void realSignaturesOfFourAlgorithmsVerify() throws Exception {
        record Case(String jar, String key, String pin) {
        }
        for (final var c : new Case[]{
                new Case("jspecify-1.0.0.jar", "jspecify.key.asc", JSPECIFY),                  // RSA
                new Case("jul-to-slf4j-2.0.18.jar", "slf4j.key.asc", SLF4J),                    // ECDSA
                new Case("android-json-0.0.20131108.vaadin1.jar", "android-json.key.asc", ANDROID_JSON), // DSA
                new Case("commons-logging-1.3.6.jar", "commons-logging.key.asc", COMMONS_LOGGING)}) {    // legacy EdDSA
            final var result = PgpVerifier.verify(real(c.jar()), real(c.jar() + ".asc"), bytes(c.key()), c.pin());
            assertEquals(Status.VALID, result.status(), c.jar() + ": " + result.message());
            assertEquals(c.pin(), result.fingerprint());
            assertTrue(result.valid());
        }
    }

    @Test
    void theFingerprintMayHaveSpacesAndCapitals() throws Exception {
        final var spaced = "41CD 49B4 EF58 76F9 E9F6 91DA BAC3 0622 3399 94C4";
        assertEquals(Status.VALID, PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), bytes("jspecify.key.asc"), spaced).status());
    }

    @Test
    void aSignatureWithTheMessageArmorOfPicocliIsReadToo() throws Exception {
        final var text = Files.readString(real("jspecify-1.0.0.jar.asc"), StandardCharsets.ISO_8859_1).replace("PGP SIGNATURE", "PGP MESSAGE");
        final var asc = Files.writeString(dir.resolve("message.asc"), text, StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("BEGIN PGP MESSAGE"));
        assertEquals(Status.VALID, PgpVerifier.verify(real("jspecify-1.0.0.jar"), asc, bytes("jspecify.key.asc"), JSPECIFY).status());
    }

    @Test
    void aChangedByteMakesItBad() throws Exception {
        final var copy = bytes("jspecify-1.0.0.jar");
        copy[copy.length / 2] ^= 1;
        final var file = Files.write(dir.resolve("jspecify-1.0.0.jar"), copy);
        final var result = PgpVerifier.verify(file, real("jspecify-1.0.0.jar.asc"), bytes("jspecify.key.asc"), JSPECIFY);
        assertEquals(Status.BAD_SIGNATURE, result.status(), result.message());
    }

    @Test
    void theSignatureOfAnotherFileIsBad() throws Exception {
        // a good signature, by the pinned key, of a different file
        final var result = PgpVerifier.verify(real("android-json-0.0.20131108.vaadin1.jar"), real("jspecify-1.0.0.jar.asc"), bytes("jspecify.key.asc"), JSPECIFY);
        assertEquals(Status.BAD_SIGNATURE, result.status(), result.message());
    }

    @Test
    void aGoodSignatureOfAKeyThatIsNotPinnedIsNotPinned() throws Exception {
        final var result = PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), bytes("jspecify.key.asc"), SLF4J);
        assertEquals(Status.NOT_PINNED, result.status(), result.message());
        assertFalse(result.valid());
        // the key data of another key: the pinned key is not in it
        final var other = PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), bytes("slf4j.key.asc"), JSPECIFY);
        assertEquals(Status.NOT_PINNED, other.status(), other.message());
    }

    @Test
    void aKeyThatHadExpiredWhenItSignedIsNotValidAtSigning() throws Exception {
        // hamcrest 3.0: signed in August 2024 by a key that the keyserver shows as valid for two years from 2018
        final var result = PgpVerifier.verify(real("hamcrest-3.0.jar"), real("hamcrest-3.0.jar.asc"), bytes("hamcrest.key.asc"), HAMCREST);
        assertEquals(Status.KEY_NOT_VALID_AT_SIGNING, result.status(), result.message());
        assertTrue(result.message().contains("fetch it again"), result.message());
    }

    @Test
    void thingsThatAreNoSignatureOrNoKeyAreNeverAPass() throws Exception {
        final var garbage = Files.writeString(dir.resolve("garbage.asc"), "-----BEGIN PGP SIGNATURE-----\n\nAAAA\n=AAAA\n-----END PGP SIGNATURE-----\n");
        assertEquals(Status.MALFORMED, PgpVerifier.verify(real("jspecify-1.0.0.jar"), garbage, bytes("jspecify.key.asc"), JSPECIFY).status());
        final var empty = Files.write(dir.resolve("empty.asc"), new byte[0]);
        assertFalse(PgpVerifier.verify(real("jspecify-1.0.0.jar"), empty, bytes("jspecify.key.asc"), JSPECIFY).valid());
        assertFalse(PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), new byte[0], JSPECIFY).valid());
        assertFalse(PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), "not a key".getBytes(StandardCharsets.UTF_8), JSPECIFY).valid());
        assertFalse(PgpVerifier.verify(real("jspecify-1.0.0.jar"), dir.resolve("missing.asc"), bytes("jspecify.key.asc"), JSPECIFY).valid());
        for (final var pin : new String[]{null, "", "abcd", "short", JSPECIFY.substring(8), "zz" + JSPECIFY.substring(2)}) {
            assertEquals(Status.MALFORMED, PgpVerifier.verify(real("jspecify-1.0.0.jar"), real("jspecify-1.0.0.jar.asc"), bytes("jspecify.key.asc"), pin).status(), String.valueOf(pin));
        }
    }

    @Test
    void aShortKeyIdIsNotAPin() {
        assertEquals(null, PgpVerifier.normalizeFingerprint("bac30622339994c4"));
        assertEquals(JSPECIFY, PgpVerifier.normalizeFingerprint(JSPECIFY.toUpperCase()));
    }

    // Keys made here, for what no real key shows: expiry, revocation, a grafted subkey, flags

    private static final Instant CREATED = Instant.parse("2024-01-01T00:00:00Z");

    private record Key(PGPPublicKeyRing publicRing, PGPSecretKeyRing secretRing, String fingerprint) {

        PGPPublicKey master() {
            return publicRing.getPublicKey();
        }

        PGPPublicKey sub() {
            final var keys = publicRing.getPublicKeys();
            keys.next();
            return keys.next();
        }

        PGPPrivateKey privateOf(final PGPPublicKey key) throws Exception {
            return secretRing.getSecretKey(key.getKeyID()).extractPrivateKey(null);
        }

        byte[] armored() throws IOException {
            final var out = new ByteArrayOutputStream();
            try (var armor = new ArmoredOutputStream(out)) {
                publicRing.encode(armor);
            }
            return out.toByteArray();
        }
    }

    /** A key with one signing or encrypting subkey; {@code masterExpiry} and {@code subExpiry} in seconds, 0 for none. */
    private static Key generate(final long masterExpiry, final long subExpiry, final boolean subSigns) throws Exception {
        final var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final var date = Date.from(CREATED);
        final PGPKeyPair masterPair = new JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, generator.generateKeyPair(), date);
        final PGPKeyPair subPair = new JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, generator.generateKeyPair(), date);
        final var masterPackets = new PGPSignatureSubpacketGenerator();
        masterPackets.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
        if (masterExpiry > 0) {
            masterPackets.setKeyExpirationTime(false, masterExpiry);
        }
        final PGPDigestCalculator sha1 = new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
        final var ringGenerator = new PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, masterPair, "Test <test@example.com>", sha1,
                masterPackets.generate(), null, new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), null);
        final var subPackets = new PGPSignatureSubpacketGenerator();
        subPackets.setKeyFlags(false, subSigns ? KeyFlags.SIGN_DATA : KeyFlags.ENCRYPT_COMMS);
        if (subExpiry > 0) {
            subPackets.setKeyExpirationTime(false, subExpiry);
        }
        ringGenerator.addSubKey(subPair, subPackets.generate(), null);
        final var publicRing = ringGenerator.generatePublicKeyRing();
        return new Key(publicRing, ringGenerator.generateSecretKeyRing(), HexFormat.of().formatHex(publicRing.getPublicKey().getFingerprint()));
    }

    /** A detached signature of {@code content}, made by {@code signer} (a key of {@code key}) at {@code at}, in a file. */
    private Path sign(final Key key, final PGPPublicKey signer, final Path file, final Instant at) throws Exception {
        final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), signer);
        generator.init(PGPSignature.BINARY_DOCUMENT, key.privateOf(signer));
        final var packets = new PGPSignatureSubpacketGenerator();
        packets.setSignatureCreationTime(false, Date.from(at));
        generator.setHashedSubpackets(packets.generate());
        generator.update(Files.readAllBytes(file));
        final var out = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out)) {
            generator.generate().encode(armor);
        }
        return Files.write(dir.resolve(file.getFileName() + "." + Long.toHexString(signer.getKeyID()) + ".asc"), out.toByteArray());
    }

    private Path content() throws IOException {
        return Files.writeString(dir.resolve("file.jar"), "the bytes of a jar");
    }

    private static final Instant LATER = CREATED.plus(Duration.ofDays(30));

    @Test
    void aSignatureOfTheSubkeyAndOfThePrimaryKeyBothCount() throws Exception {
        final var key = generate(0, 0, true);
        final var file = content();
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), key.armored(), key.fingerprint()).status());
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.master(), file, LATER), key.armored(), key.fingerprint()).status());
    }

    @Test
    void anExpiryCountsAtTheTimeOfSigning() throws Exception {
        final var key = generate(Duration.ofDays(10).toSeconds(), 0, true);
        final var file = content();
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.master(), file, CREATED.plus(Duration.ofDays(5))), key.armored(), key.fingerprint()).status());
        final var late = PgpVerifier.verify(file, sign(key, key.master(), file, CREATED.plus(Duration.ofDays(20))), key.armored(), key.fingerprint());
        assertEquals(Status.KEY_NOT_VALID_AT_SIGNING, late.status(), late.message());
        // the primary key's expiry counts for the subkey too
        final var subLate = PgpVerifier.verify(file, sign(key, key.sub(), file, CREATED.plus(Duration.ofDays(20))), key.armored(), key.fingerprint());
        assertEquals(Status.KEY_NOT_VALID_AT_SIGNING, subLate.status(), subLate.message());
        // a signature older than the key
        final var early = PgpVerifier.verify(file, sign(key, key.master(), file, CREATED.minus(Duration.ofDays(1))), key.armored(), key.fingerprint());
        assertEquals(Status.KEY_NOT_VALID_AT_SIGNING, early.status(), early.message());
    }

    @Test
    void aSubkeyThatExpiredIsNotValidEvenWhenThePrimaryKeyIs() throws Exception {
        final var key = generate(0, Duration.ofDays(10).toSeconds(), true);
        final var file = content();
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, CREATED.plus(Duration.ofDays(5))), key.armored(), key.fingerprint()).status());
        assertEquals(Status.KEY_NOT_VALID_AT_SIGNING,
                PgpVerifier.verify(file, sign(key, key.sub(), file, CREATED.plus(Duration.ofDays(20))), key.armored(), key.fingerprint()).status());
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.master(), file, CREATED.plus(Duration.ofDays(20))), key.armored(), key.fingerprint()).status());
    }

    @Test
    void aSubkeyThatMayOnlyEncryptCannotSign() throws Exception {
        final var key = generate(0, 0, false);
        final var file = content();
        final var result = PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), key.armored(), key.fingerprint());
        assertEquals(Status.KEY_CANNOT_SIGN, result.status(), result.message());
    }

    @Test
    void aRevokedKeyOrSubkeyIsRefused() throws Exception {
        final var file = content();

        final var key = generate(0, 0, true);
        final var generatorOfRevocation = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), key.master());
        generatorOfRevocation.init(PGPSignature.KEY_REVOCATION, key.privateOf(key.master()));
        final var revocation = generatorOfRevocation.generateCertification(key.master());
        final var revokedMaster = PGPPublicKey.addCertification(key.master(), revocation);
        final var revokedRing = PGPPublicKeyRing.insertPublicKey(key.publicRing(), revokedMaster);
        final var out = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out)) {
            revokedRing.encode(armor);
        }
        final var result = PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), out.toByteArray(), key.fingerprint());
        assertEquals(Status.KEY_REVOKED, result.status(), result.message());
        assertTrue(PgpKeys.describe(out.toByteArray(), key.fingerprint()).revoked(), "the key command shows it");

        final var key2 = generate(0, 0, true);
        final var generatorOfSub = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), key2.master());
        generatorOfSub.init(PGPSignature.SUBKEY_REVOCATION, key2.privateOf(key2.master()));
        final var subRevocation = generatorOfSub.generateCertification(key2.master(), key2.sub());
        final var revokedSub = PGPPublicKey.addCertification(key2.sub(), subRevocation);
        final var revokedRing2 = PGPPublicKeyRing.insertPublicKey(key2.publicRing(), revokedSub);
        final var out2 = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out2)) {
            revokedRing2.encode(armor);
        }
        assertEquals(Status.KEY_REVOKED, PgpVerifier.verify(file, sign(key2, key2.sub(), file, LATER), out2.toByteArray(), key2.fingerprint()).status());
        final var shown = PgpKeys.describe(out2.toByteArray(), key2.fingerprint());
        assertFalse(shown.revoked());
        assertTrue(shown.subKeys().get(0).revoked());
        // the primary key of that ring is not revoked
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key2, key2.master(), file, LATER), out2.toByteArray(), key2.fingerprint()).status());
    }

    /** The key data of {@code key} with the signatures added to its primary key. */
    private static byte[] withOnMaster(final Key key, final PGPSignature... signatures) throws Exception {
        PGPPublicKey master = key.master();
        for (final var s : signatures) {
            master = PGPPublicKey.addCertification(master, s);
        }
        final var out = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out)) {
            PGPPublicKeyRing.insertPublicKey(key.publicRing(), master).encode(armor);
        }
        return out.toByteArray();
    }

    /** A direct-key signature of {@code key} by {@code by} (the key itself, or another one), naming {@code revoker} as the designated revoker. */
    private static PGPSignature declaring(final Key key, final Key by, final Key revoker) throws Exception {
        final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), by.master());
        generator.init(PGPSignature.DIRECT_KEY, by.privateOf(by.master()));
        final var packets = new PGPSignatureSubpacketGenerator();
        packets.setSignatureCreationTime(false, Date.from(CREATED));
        packets.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
        packets.setRevocationKey(false, PGPPublicKey.RSA_GENERAL, revoker.master().getFingerprint());
        generator.setHashedSubpackets(packets.generate());
        return generator.generateCertification(key.master());
    }

    private static PGPSignature revocationBy(final Key key, final Key by) throws Exception {
        final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), by.master());
        generator.init(PGPSignature.KEY_REVOCATION, by.privateOf(by.master()));
        return generator.generateCertification(key.master());
    }

    @Test
    void aRevocationByTheDesignatedRevokerOfTheKeyCountsAndOthersDoNot() throws Exception {
        final var file = content();
        final var key = generate(0, 0, true);
        final var revoker = generate(0, 0, true);
        final var attacker = generate(0, 0, true);

        // the key names the revoker itself, and the revoker revoked it: refused, and the message says why
        final var revoked = withOnMaster(key, declaring(key, key, revoker), revocationBy(key, revoker));
        final var result = PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), revoked, key.fingerprint());
        assertEquals(Status.KEY_REVOKED, result.status(), result.message());
        assertTrue(result.message().contains("designated revoker " + HexFormat.of().formatHex(revoker.master().getFingerprint())), result.message());
        assertTrue(PgpKeys.describe(revoked, key.fingerprint()).revoked(), "the key command shows it too");

        // the revoker is named, but a revocation by another key does nothing
        final var byAttacker = withOnMaster(key, declaring(key, key, revoker), revocationBy(key, attacker));
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), byAttacker, key.fingerprint()).status());

        // a revoker that the key did not name does nothing
        final var unnamed = withOnMaster(key, revocationBy(key, revoker));
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), unnamed, key.fingerprint()).status());

        // a naming by someone else (a signature that does not verify against the key) is not the key naming a revoker
        final var forgedNaming = withOnMaster(key, declaring(key, attacker, revoker), revocationBy(key, revoker));
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), forgedNaming, key.fingerprint()).status());

        // the key without any of it
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(key, key.sub(), file, LATER), key.armored(), key.fingerprint()).status());
    }

    /** A revocation of {@code key} that says that {@code claimed} made it, but is signed by {@code by}. */
    private static PGPSignature revocationClaiming(final Key key, final Key by, final Key claimed) throws Exception {
        final var generator = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), by.master());
        generator.init(PGPSignature.KEY_REVOCATION, by.privateOf(by.master()));
        final var packets = new PGPSignatureSubpacketGenerator();
        packets.setIssuerKeyID(true, claimed.master().getKeyID());
        packets.setIssuerFingerprint(false, claimed.master());
        generator.setHashedSubpackets(packets.generate());
        return generator.generateCertification(key.master());
    }

    @Test
    void theRevocationOfADesignatedRevokerIsCheckedWhenItsKeyIsKnownAndAForgeryIsIgnored() throws Exception {
        final var file = content();
        final var key = generate(0, 0, true);
        final var revoker = generate(0, 0, true);
        final var attacker = generate(0, 0, true);
        final var revokerData = revoker.armored();
        final java.util.function.Function<String, byte[]> revokerKeys = fingerprint -> fingerprint.equals(revoker.fingerprint()) ? revokerData : null;
        final var signature = sign(key, key.sub(), file, LATER);

        // a genuine revocation: refused, and the message says that it was checked
        final var genuine = withOnMaster(key, declaring(key, key, revoker), revocationBy(key, revoker));
        final var checked = PgpVerifier.verify(file, signature, genuine, key.fingerprint(), revokerKeys);
        assertEquals(Status.KEY_REVOKED, checked.status(), checked.message());
        assertTrue(checked.message().contains("checked against the key of the revoker"), checked.message());

        // a revocation that says it is the revoker's, but is signed by someone else: without the key of the revoker it counts (the safe side), with it it is nothing
        final var forged = withOnMaster(key, declaring(key, key, revoker), revocationClaiming(key, attacker, revoker));
        final var unchecked = PgpVerifier.verify(file, signature, forged, key.fingerprint());
        assertEquals(Status.KEY_REVOKED, unchecked.status(), unchecked.message());
        assertTrue(unchecked.message().contains("cannot be checked without the key of the revoker") && unchecked.message().contains("deps keys fetch " + revoker.fingerprint()), unchecked.message());
        assertEquals(Status.VALID, PgpVerifier.verify(file, signature, forged, key.fingerprint(), revokerKeys).status());

        // with the key of another one given for the revoker, or data that is no key, the revocation counts as before
        assertEquals(Status.KEY_REVOKED, PgpVerifier.verify(file, signature, genuine, key.fingerprint(), fingerprint -> "no key".getBytes()).status());
        final var attackerData = attacker.armored();
        assertEquals(Status.KEY_REVOKED, PgpVerifier.verify(file, signature, genuine, key.fingerprint(), fingerprint -> attackerData).status(), "a key that is not the revoker's is not the revoker");
    }

    @Test
    void aRevokerWhoseOwnKeyIsRevokedOrExpiredStillRevokesButTheMessageSaysSo() throws Exception {
        final var file = content();
        final var key = generate(0, 0, true);
        final var signature = sign(key, key.sub(), file, LATER);

        final var expired = generate(3600, 0, true);   // valid for an hour after 2020-ish creation; it signs now
        final var byExpired = withOnMaster(key, declaring(key, key, expired), revocationBy(key, expired));
        final var expiredData = expired.armored();
        final var first = PgpVerifier.verify(file, signature, byExpired, key.fingerprint(), fingerprint -> fingerprint.equals(expired.fingerprint()) ? expiredData : null);
        assertEquals(Status.KEY_REVOKED, first.status(), first.message());
        assertTrue(first.message().contains("checked against the key of the revoker") && first.message().contains("had expired when it signed the revocation"), first.message());

        final var gone = generate(0, 0, true);
        final var byGone = withOnMaster(key, declaring(key, key, gone), revocationBy(key, gone));
        final var goneData = withOnMaster(gone, revocationBy(gone, gone));
        final var second = PgpVerifier.verify(file, signature, byGone, key.fingerprint(), fingerprint -> fingerprint.equals(gone.fingerprint()) ? goneData : null);
        assertEquals(Status.KEY_REVOKED, second.status(), second.message());
        assertTrue(second.message().contains("the key of the revoker is itself revoked"), second.message());

        // a revoker that is fine has no note
        final var fine = generate(0, 0, true);
        final var byFine = withOnMaster(key, declaring(key, key, fine), revocationBy(key, fine));
        final var fineData = fine.armored();
        final var third = PgpVerifier.verify(file, signature, byFine, key.fingerprint(), fingerprint -> fineData);
        assertTrue(third.message().contains("checked against the key of the revoker") && !third.message().contains("itself revoked") && !third.message().contains("expired"), third.message());
    }

    @Test
    void aRevocationBySomeoneElseDoesNothing() throws Exception {
        final var victim = generate(0, 0, true);
        final var attacker = generate(0, 0, true);
        final var file = content();
        final var forger = new PGPSignatureGenerator(new JcaPGPContentSignerBuilder(PGPPublicKey.RSA_GENERAL, HashAlgorithmTags.SHA256), attacker.master());
        forger.init(PGPSignature.KEY_REVOCATION, attacker.privateOf(attacker.master()));
        final var forged = forger.generateCertification(victim.master());
        final var withForged = PGPPublicKeyRing.insertPublicKey(victim.publicRing(), PGPPublicKey.addCertification(victim.master(), forged));
        final var out = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out)) {
            withForged.encode(armor);
        }
        assertEquals(Status.VALID, PgpVerifier.verify(file, sign(victim, victim.sub(), file, LATER), out.toByteArray(), victim.fingerprint()).status());
    }

    @Test
    void aSubkeyThatSomeoneElseBoundToTheKeyDataIsNotTheKey() throws Exception {
        final var victim = generate(0, 0, true);
        final var attacker = generate(0, 0, true);
        final var file = content();
        // the attacker puts its own subkey, with its own binding signature (made by the attacker's primary key), into the data of the key that is pinned
        final var grafted = PGPPublicKeyRing.insertPublicKey(victim.publicRing(), attacker.sub());
        final var out = new ByteArrayOutputStream();
        try (var armor = new ArmoredOutputStream(out)) {
            grafted.encode(armor);
        }
        final var signature = sign(attacker, attacker.sub(), file, LATER);
        final var result = PgpVerifier.verify(file, signature, out.toByteArray(), victim.fingerprint());
        assertEquals(Status.MALFORMED, result.status(), result.message());
        assertTrue(result.message().contains("binding signature"), result.message());
        // and a signature of the attacker's own key is not pinned at all
        final var own = PgpVerifier.verify(file, sign(attacker, attacker.master(), file, LATER), victim.armored(), victim.fingerprint());
        assertEquals(Status.NOT_PINNED, own.status(), own.message());
    }
}
