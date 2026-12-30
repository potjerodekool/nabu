package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.Security;
import java.util.Arrays;
import java.util.Map;

/**
 * A signing key on a hardware token or another PKCS#11 module, through the SunPKCS11 provider of the JDK. The key stays on the token. It is an
 * ECDSA key on P-256 with a certificate under an alias, as {@code keytool} and the tools of the vendors make it.
 *
 * <p>The configuration file of the provider names the library that is <i>loaded into this process</i>, so it is refused in the project or in a
 * repository, like a key file: what a project brings may not choose code that runs. The PIN is only read from a reference ({@code env:NAME} or
 * {@code keychain:NAME}) and is not put in a message or an exception.
 */
final class Pkcs11Keys {

    private Pkcs11Keys() {
    }

    static KeyFiles.Pair load(final Path configuration, final String alias, final String pinReference, final Path projectDirectory,
                              final Map<String, String> environment) {
        final var file = configuration.toAbsolutePath();
        if (KeyFiles.insideRepository(file, projectDirectory)) {
            throw new SupplyException("the PKCS#11 configuration " + file + " is in the project or in a repository; it names a library that "
                    + "is loaded, so keep it outside");
        }
        if (!Files.isRegularFile(file)) {
            throw new SupplyException("there is no PKCS#11 configuration " + file);
        }
        final char[] pin = KeyFiles.readSecret(pinReference, environment).strip().toCharArray();
        try {
            final var base = Security.getProvider("SunPKCS11");
            if (base == null) {
                throw new SupplyException("this Java runtime has no PKCS#11 provider (module jdk.crypto.cryptoki)");
            }
            final Provider provider = base.configure(file.toString());
            final var store = KeyStore.getInstance("PKCS11", provider);
            store.load(null, pin);
            final var certificate = store.getCertificate(alias);
            if (!(store.getKey(alias, null) instanceof PrivateKey privateKey) || certificate == null) {
                throw new SupplyException("the token has no private key with a certificate under the alias " + alias);
            }
            return new KeyFiles.Pair(privateKey, KeyFiles.ecdsaText(certificate.getPublicKey()), provider);
        } catch (final SupplyException e) {
            throw e;
        } catch (final IOException | GeneralSecurityException | RuntimeException e) {
            // the code of the token (CKR_PIN_INCORRECT, ...) is in the innermost cause; the PIN is in none of them
            Throwable cause = e;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            throw new SupplyException("cannot use the PKCS#11 token: " + cause.getMessage());
        } finally {
            Arrays.fill(pin, '\0');
        }
    }
}
