package io.github.potjerodekool.nabu.security.pgp;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PgpKeysTest {

    private static final String JSPECIFY = "41cd49b4ef5876f9e9f691dabac30622339994c4";
    private static final String HAMCREST = "e3a9f95079e84ce201f7cf60bede11eaf1164480";

    private static byte[] bytes(final String name) throws Exception {
        return Files.readAllBytes(Path.of(PgpKeysTest.class.getResource("/real/" + name).toURI()));
    }

    @Test
    void describesARealKey() throws Exception {
        final var info = PgpKeys.describe(bytes("jspecify.key.asc"), JSPECIFY);
        assertEquals(JSPECIFY, info.fingerprint());
        assertEquals("RSA", info.algorithm());
        assertTrue(info.bits() >= 2048, String.valueOf(info.bits()));
        assertTrue(info.certified());
        assertFalse(info.revoked());
        assertFalse(info.userIds().isEmpty());
        assertEquals(1, info.subKeys().size());
        assertTrue(info.subKeys().get(0).bound(), "the subkey has a binding signature that verifies");
        assertNotNull(info.created());
    }

    @Test
    void anExpiryIsShownFromTheSignatureThatVerifies() throws Exception {
        final var info = PgpKeys.describe(bytes("hamcrest.key.asc"), HAMCREST);
        assertEquals(Instant.parse("2020-11-20T07:59:08Z"), info.expires(), "created 2018-11-21 plus two years");
        assertNull(PgpKeys.describe(bytes("jspecify.key.asc"), JSPECIFY).expires());
    }

    @Test
    void theDataOfOneKeyCanBeCutOutAndIsStillThatKey() throws Exception {
        final var cut = PgpKeys.extract(bytes("jspecify.key.asc"), JSPECIFY);
        assertTrue(new String(cut, StandardCharsets.US_ASCII).startsWith("-----BEGIN PGP PUBLIC KEY BLOCK-----"));
        assertTrue(PgpKeys.holds(cut, JSPECIFY));
        assertEquals(PgpKeys.describe(bytes("jspecify.key.asc"), JSPECIFY), PgpKeys.describe(cut, JSPECIFY));
        // and it verifies a signature as the data from the keyserver did
        final var jar = Path.of(PgpKeysTest.class.getResource("/real/jspecify-1.0.0.jar").toURI());
        final var asc = Path.of(PgpKeysTest.class.getResource("/real/jspecify-1.0.0.jar.asc").toURI());
        assertTrue(PgpVerifier.verify(jar, asc, cut, JSPECIFY).valid());
    }

    @Test
    void aKeyThatIsNotInTheDataOrNotAFullFingerprintIsRefused() throws Exception {
        assertFalse(PgpKeys.holds(bytes("jspecify.key.asc"), HAMCREST));
        assertThrows(PgpKeyException.class, () -> PgpKeys.describe(bytes("jspecify.key.asc"), HAMCREST));
        assertThrows(PgpKeyException.class, () -> PgpKeys.extract(bytes("jspecify.key.asc"), "bac30622339994c4"));
        assertThrows(PgpKeyException.class, () -> PgpKeys.describe(new byte[0], JSPECIFY));
        assertThrows(PgpKeyException.class, () -> PgpKeys.describe("not a key".getBytes(StandardCharsets.UTF_8), JSPECIFY));
        assertFalse(PgpKeys.holds(new byte[0], JSPECIFY));
    }

    @Test
    void whoASignatureClaimsToBeFromAndWhichPrimaryKeyThatIs() throws Exception {
        final var asc = Path.of(PgpKeysTest.class.getResource("/real/jspecify-1.0.0.jar.asc").toURI());
        final var issuer = PgpKeys.issuerOf(asc);
        assertNotNull(issuer);
        assertEquals(16, issuer.keyId().length());
        // the key id of a subkey or of the primary key leads to the primary key, which is what is pinned
        assertEquals(JSPECIFY, PgpKeys.primaryOf(bytes("jspecify.key.asc"), issuer.keyId()));
        assertEquals(JSPECIFY, PgpKeys.primaryOf(bytes("jspecify.key.asc"), JSPECIFY.substring(24)), "the key id of the primary key itself");
        assertNull(PgpKeys.primaryOf(bytes("hamcrest.key.asc"), issuer.keyId()), "another key does not have it");
        assertNull(PgpKeys.primaryOf(new byte[0], issuer.keyId()));
        final var garbage = Files.writeString(Files.createTempFile("not-a-signature", ".asc"), "nothing");
        assertNull(PgpKeys.issuerOf(garbage));
        assertNull(PgpKeys.issuerOf(Path.of("does-not-exist.asc")));
    }
}
