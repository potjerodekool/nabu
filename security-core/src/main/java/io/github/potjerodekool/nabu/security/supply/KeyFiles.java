package io.github.potjerodekool.nabu.security.supply;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

/**
 * Signing keys. Keys that Nabu makes are Ed25519 (the algorithm of the JDK, nothing to install); a key on a hardware token is ECDSA on the curve
 * P-256 ({@link Pkcs11Keys}), because the PKCS#11 provider of the JDK has no Ed25519. A private key is a text of three lines, {@code nabu-ed25519-private/1},
 * the PKCS#8 key in base64 and the public key as {@code ed25519:<base64>}; a public key is the last line alone.
 *
 * <p><b>The private key is only ever read from a reference, and never from inside the project.</b> {@code env:NAME} is an environment
 * variable that holds the text above; anything else is the path of a file. A file in the project directory, or in a directory that has
 * a {@code .git}, is refused: a key there ends up in the repository. {@code keychain:NAME} is kept by the
 * keychain of the operating system ({@link Keychain}), as the base64 of that text. The key is not put in a message, not in the arguments of a command and not in an exception.
 */
public final class KeyFiles {

    public static final String HEADER = "nabu-ed25519-private/1";
    public static final String PUBLIC_PREFIX = "ed25519:";
    public static final String ECDSA_PREFIX = "ecdsa-p256:";

    private KeyFiles() {
    }

    /** A private key together with its public key; {@code provider} is that of the token that holds the key, else null. */
    public record Pair(PrivateKey privateKey, String publicKey, Provider provider) {

        public Pair(final PrivateKey privateKey, final String publicKey) {
            this(privateKey, publicKey, null);
        }
    }

    /** The name of the algorithm of a public key, as a signature file says it. */
    static String algorithm(final String publicText) {
        return publicText.startsWith(ECDSA_PREFIX) ? "ECDSA-P256" : "Ed25519";
    }

    /** The name under which the JDK signs and verifies with a key of this kind. */
    static String jcaAlgorithm(final String publicText) {
        return publicText.startsWith(ECDSA_PREFIX) ? "SHA256withECDSA" : "Ed25519";
    }

    /** The public key text of an ECDSA key, refused when the key is on another curve than P-256. */
    static String ecdsaText(final PublicKey key) {
        requireP256(key);
        return ECDSA_PREFIX + Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static void requireP256(final PublicKey key) {
        try {
            final var parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            final var p256 = parameters.getParameterSpec(ECParameterSpec.class);
            if (!(key instanceof ECPublicKey ec) || !ec.getParams().getCurve().equals(p256.getCurve())
                    || !ec.getParams().getGenerator().equals(p256.getGenerator()) || !ec.getParams().getOrder().equals(p256.getOrder())) {
                throw new SupplyException("an ECDSA key has to be on the curve P-256 (secp256r1)");
            }
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes a new key pair: the private key to {@code privateFile} (readable by the owner only where the system has such rights). */
    public static String generate(final Path privateFile, final Path publicFile, final Path projectDirectory) {
        if (insideRepository(privateFile, projectDirectory)) {
            throw new SupplyException("the private key must not be in the project or in a repository: " + privateFile
                    + " (choose a place outside it, for example in your home directory)");
        }
        if (Files.exists(privateFile) || Files.exists(publicFile)) {
            throw new SupplyException("not overwriting " + (Files.exists(privateFile) ? privateFile : publicFile));
        }
        try {
            final var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            final var publicText = PUBLIC_PREFIX + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
            final var privateText = HEADER + "\n" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n" + publicText + "\n";
            Files.createDirectories(privateFile.toAbsolutePath().getParent());
            try {
                Files.createFile(privateFile, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } catch (final UnsupportedOperationException e) {
                Files.createFile(privateFile);
            }
            Files.writeString(privateFile, privateText, StandardCharsets.UTF_8);
            Files.createDirectories(publicFile.toAbsolutePath().getParent());
            Files.writeString(publicFile, publicText + "\n", StandardCharsets.UTF_8);
            return publicText;
        } catch (final GeneralSecurityException | IOException e) {
            throw new SupplyException("cannot write the key pair: " + e.getMessage());
        }
    }

    /** Writes a new key pair with the private key in the keychain under {@code name}; a key that is there is not replaced. */
    public static String generateInKeychain(final String name, final Path publicFile, final Keychain keychain) {
        checkName(name);
        if (Files.exists(publicFile)) {
            throw new SupplyException("not overwriting " + publicFile);
        }
        if (keychain.read(name) != null) {
            throw new SupplyException("not overwriting keychain:" + name);
        }
        try {
            final var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            final var publicText = PUBLIC_PREFIX + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
            final var privateText = HEADER + "\n" + Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()) + "\n" + publicText + "\n";
            keychain.write(name, Base64.getEncoder().encodeToString(privateText.getBytes(StandardCharsets.UTF_8)));
            Files.createDirectories(publicFile.toAbsolutePath().getParent());
            Files.writeString(publicFile, publicText + "\n", StandardCharsets.UTF_8);
            return publicText;
        } catch (final GeneralSecurityException | IOException e) {
            throw new SupplyException("cannot write the key pair: " + e.getMessage());
        }
    }

    /**
     * The secret behind a reference of the policy: {@code env:NAME} or {@code keychain:NAME}, for a tool that needs a key. A signing key of Nabu is never
     * given out this way.
     */
    public static String readSecret(final String reference, final Map<String, String> environment) {
        return readSecret(reference, environment, Keychain.system());
    }

    static String readSecret(final String reference, final Map<String, String> environment, final Keychain keychain) {
        final String secret;
        if (reference.startsWith("env:")) {
            secret = environment.get(reference.substring("env:".length()));
        } else if (reference.startsWith("keychain:")) {
            final var name = reference.substring("keychain:".length());
            checkName(name);
            secret = keychain.read(name);
        } else {
            throw new SupplyException("a secret is referred to as env:NAME or keychain:NAME");
        }
        if (secret == null || secret.isBlank()) {
            throw new SupplyException("there is no secret at " + reference
                    + (reference.startsWith("keychain:") ? "; put it there with: nabu security credential set " + reference : ""));
        }
        if (isSigningKey(secret)) {
            throw new SupplyException(reference + " is a signing key of nabu; it is not given to a tool");
        }
        return secret;
    }

    /**
     * Keeps a secret that a tool needs (an API key) under {@code name}, replacing an earlier one. A signing key that is there is not replaced.
     */
    static void storeSecret(final String name, final String secret, final Keychain keychain) {
        checkName(name);
        // the keychain program of macOS reads the secret as part of a command line: nothing that it would interpret
        if (!secret.matches("[A-Za-z0-9+/=._:~@%^-]{1,1000}")) {
            throw new SupplyException("a secret has 1 to 1000 characters: letters, digits and + / = . _ : ~ @ % ^ - only");
        }
        final var present = keychain.read(name);
        if (present != null && isSigningKey(present)) {
            throw new SupplyException("not overwriting keychain:" + name + ": it holds a signing key");
        }
        keychain.write(name, secret);
    }

    private static boolean isSigningKey(final String secret) {
        if (secret.startsWith(HEADER)) {
            return true;
        }
        try {
            return new String(Base64.getDecoder().decode(secret.strip()), StandardCharsets.UTF_8).startsWith(HEADER);
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    private static void checkName(final String name) {
        if (!name.matches("[A-Za-z0-9_./-]+") || name.startsWith("-")) {
            throw new SupplyException("the name of a keychain entry has letters, digits, '_', '.', '/' and '-' only, and does not start with '-'");
        }
    }

    public static Pair loadPrivate(final String reference, final Path projectDirectory, final Map<String, String> environment) {
        return loadPrivate(reference, projectDirectory, environment, Keychain.system());
    }

    static Pair loadPrivate(final String reference, final Path projectDirectory, final Map<String, String> environment, final Keychain keychain) {
        final String text;
        if (reference.startsWith("env:")) {
            text = environment.get(reference.substring(4));
            if (text == null || text.isBlank()) {
                throw new SupplyException("the environment variable " + reference.substring(4) + " is not set");
            }
        } else if (reference.startsWith("keychain:")) {
            final var name = reference.substring("keychain:".length());
            checkName(name);
            final var secret = keychain.read(name);
            if (secret == null) {
                throw new SupplyException("there is no keychain:" + name + "; make one with: nabu security keygen --private keychain:" + name + " --public <file>");
            }
            try {
                text = new String(Base64.getDecoder().decode(secret), StandardCharsets.UTF_8);
            } catch (final IllegalArgumentException e) {
                throw new SupplyException("keychain:" + name + " is not a key that nabu wrote; nothing of it is shown here");
            }
        } else {
            final var file = Path.of(reference).toAbsolutePath();
            if (insideRepository(file, projectDirectory)) {
                throw new SupplyException("the key file " + file + " is in the project or in a repository; a key there is committed sooner or later. "
                        + "Move it out of it.");
            }
            try {
                text = Files.readString(file, StandardCharsets.UTF_8);
            } catch (final IOException e) {
                throw new SupplyException("cannot read the key file " + file + ": " + e.getMessage());
            }
        }
        final var lines = text.strip().split("\\R");
        if (lines.length != 3 || !lines[0].equals(HEADER) || !lines[2].startsWith(PUBLIC_PREFIX)) {
            throw new SupplyException("the key is not a " + HEADER + " key (three lines); nothing of it is shown here");
        }
        try {
            final var key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(lines[1].strip())));
            return new Pair(key, lines[2].strip());
        } catch (final GeneralSecurityException | IllegalArgumentException e) {
            throw new SupplyException("the key cannot be read as an Ed25519 key; nothing of it is shown here");
        }
    }

    /** A public key from {@code ed25519:<base64>} or {@code ecdsa-p256:<base64>}, or from the file that has that text. */
    public static String readPublic(final String textOrFile) {
        var text = textOrFile.strip();
        if (!text.startsWith(PUBLIC_PREFIX) && !text.startsWith(ECDSA_PREFIX)) {
            try {
                text = Files.readString(Path.of(textOrFile), StandardCharsets.UTF_8).strip();
            } catch (final IOException | RuntimeException e) {
                throw new SupplyException("not a public key (" + PUBLIC_PREFIX + "<base64> or " + ECDSA_PREFIX + "<base64>) and not a file with one: " + textOrFile);
            }
        }
        parsePublic(text);
        return text;
    }

    public static PublicKey parsePublic(final String text) {
        final boolean ecdsa = text.startsWith(ECDSA_PREFIX);
        if (!ecdsa && !text.startsWith(PUBLIC_PREFIX)) {
            throw new SupplyException("a public key starts with " + PUBLIC_PREFIX + " or " + ECDSA_PREFIX);
        }
        try {
            final var encoded = Base64.getDecoder().decode(text.substring((ecdsa ? ECDSA_PREFIX : PUBLIC_PREFIX).length()));
            final var key = KeyFactory.getInstance(ecdsa ? "EC" : "Ed25519").generatePublic(new X509EncodedKeySpec(encoded));
            if (ecdsa) {
                requireP256(key);
            }
            return key;
        } catch (final GeneralSecurityException | IllegalArgumentException e) {
            throw new SupplyException("not " + (ecdsa ? "an ECDSA" : "an Ed25519") + " public key: " + text);
        }
    }

    /** A short name for a key: the first 16 characters of the SHA-256 of the public key text. */
    public static String keyId(final String publicText) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(publicText.getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (final GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True if the file is in the project directory or below a directory that has a {@code .git} or a {@code project.toml}. */
    static boolean insideRepository(final Path file, final Path projectDirectory) {
        final var absolute = file.toAbsolutePath().normalize();
        if (projectDirectory != null && absolute.startsWith(projectDirectory.toAbsolutePath().normalize())) {
            return true;
        }
        for (var dir = absolute.getParent(); dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git")) || Files.exists(dir.resolve("project.toml"))) {
                return true;
            }
        }
        return false;
    }
}
