package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.ProviderException;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Set;

/**
 * Detached signatures: {@code <file>.nabu-sig}, a JSON file with the SHA-256 of the file, the time, the public key that signed and the
 * signature (Ed25519, or ECDSA P-256 for a key on a token; the {@code algorithm} of the file says which) over {@code nabu-signature/1}, the hash,
 * the file name and the time. A signature says <i>which key signed these
 * bytes</i>; whether that key counts is decided by the trusted keys of the policy ({@code signing.trusted-keys}) or the keys given to
 * {@code verify}. A valid signature of a key that is not trusted is not a valid signature.
 */
public final class Signatures {

    public static final String FORMAT = "nabu-signature/1";
    public static final String SUFFIX = ".nabu-sig";

    private Signatures() {
    }

    /** Why a file does or does not count as signed. */
    public enum Status { VALID, MISSING, MALFORMED, CHANGED, BAD_SIGNATURE, UNTRUSTED, REVOKED }

    public record Result(Status status, String message, String keyId) {

        public boolean valid() {
            return status == Status.VALID;
        }
    }

    public static Path signatureFile(final Path file) {
        return file.resolveSibling(file.getFileName() + SUFFIX);
    }

    public static Path sign(final Path file, final KeyFiles.Pair key, final Instant now) {
        try {
            final var sha = sha256(file);
            final var time = now.toString();
            final var jca = KeyFiles.jcaAlgorithm(key.publicKey());
            final var signer = key.provider() == null ? Signature.getInstance(jca) : Signature.getInstance(jca, key.provider());
            signer.initSign(key.privateKey());
            signer.update(message(sha, file.getFileName().toString(), time));
            final var map = new LinkedHashMap<String, Object>();
            map.put("format", FORMAT);
            map.put("algorithm", KeyFiles.algorithm(key.publicKey()));
            map.put("file", file.getFileName().toString());
            map.put("sha256", sha);
            map.put("signedAt", time);
            map.put("keyId", KeyFiles.keyId(key.publicKey()));
            map.put("publicKey", key.publicKey());
            map.put("signature", Base64.getEncoder().encodeToString(signer.sign()));
            final var target = signatureFile(file);
            Files.writeString(target, Json.write(map), StandardCharsets.UTF_8);
            return target;
        } catch (final GeneralSecurityException | IOException | ProviderException e) {
            throw new SupplyException("cannot sign " + file + ": " + e.getClass().getSimpleName());
        }
    }

    /**
     * @param signature the signature file, or null for the one next to the file
     * @param trusted   the public keys ({@code ed25519:...}) that count; with none, nothing is trusted
     */
    public static Result verify(final Path file, final Path signature, final Set<String> trusted) {
        return verify(file, signature, trusted, Set.of());
    }

    /**
     * @param revoked more revocations than those that come with this Nabu ({@link RevokedKeys#official()} always counts): a signature of such a key is
     *                {@link Status#REVOKED}, whatever {@code trusted} says
     */
    public static Result verify(final Path file, final Path signature, final Set<String> trusted, final Set<String> revoked) {
        final var sig = signature != null ? signature : signatureFile(file);
        if (!Files.exists(file)) {
            return new Result(Status.MISSING, file + " does not exist", null);
        }
        if (!Files.exists(sig)) {
            return new Result(Status.MISSING, file.getFileName() + " has no signature (" + sig.getFileName() + " does not exist)", null);
        }
        final String keyText;
        final byte[] signed;
        final String recorded;
        final String signedAt;
        try {
            final var map = JsonReader.object(JsonReader.parse(Files.readString(sig, StandardCharsets.UTF_8)));
            if (!FORMAT.equals(map.get("format")) || !"Ed25519".equals(map.get("algorithm")) && !"ECDSA-P256".equals(map.get("algorithm"))) {
                return new Result(Status.MALFORMED, sig.getFileName() + " is not a " + FORMAT + " signature with Ed25519 or ECDSA-P256", null);
            }
            keyText = (String) map.get("publicKey");
            signed = Base64.getDecoder().decode((String) map.get("signature"));
            recorded = (String) map.get("sha256");
            signedAt = (String) map.get("signedAt");
            if (keyText == null || recorded == null || signedAt == null || !recorded.matches("[0-9a-f]{64}")) {
                return new Result(Status.MALFORMED, sig.getFileName() + " lacks a field", null);
            }
            if (!KeyFiles.algorithm(keyText).equals(map.get("algorithm"))) {
                return new Result(Status.MALFORMED, sig.getFileName() + " names another algorithm than that of its key", null);
            }
        } catch (final IOException | RuntimeException e) {
            return new Result(Status.MALFORMED, sig.getFileName() + " cannot be read as a signature", null);
        }
        final var keyId = KeyFiles.keyId(keyText);
        if (RevokedKeys.contains(RevokedKeys.with(revoked), keyText)) {
            return new Result(Status.REVOKED, "the signature of " + file.getFileName() + " is by key " + keyId + ", which has been revoked", keyId);
        }
        try {
            if (!recorded.equals(sha256(file))) {
                return new Result(Status.CHANGED, file.getFileName() + " is not the file that was signed (its SHA-256 differs)", keyId);
            }
            final var verifier = Signature.getInstance(KeyFiles.jcaAlgorithm(keyText));
            verifier.initVerify(KeyFiles.parsePublic(keyText));
            verifier.update(message(recorded, file.getFileName().toString(), signedAt));
            if (!verifier.verify(signed)) {
                return new Result(Status.BAD_SIGNATURE, "the signature of " + file.getFileName() + " does not verify with key " + keyId, keyId);
            }
        } catch (final GeneralSecurityException | IOException | RuntimeException e) {
            return new Result(Status.BAD_SIGNATURE, "the signature of " + file.getFileName() + " cannot be checked", keyId);
        }
        if (trusted.isEmpty()) {
            return new Result(Status.UNTRUSTED, "the signature of " + file.getFileName() + " is by key " + keyId
                    + ", and no trusted key is set (signing.trusted-keys in the policy, or --key)", keyId);
        }
        if (!trusted.contains(keyText)) {
            return new Result(Status.UNTRUSTED, "the signature of " + file.getFileName() + " is by key " + keyId + ", which is not trusted", keyId);
        }
        return new Result(Status.VALID, file.getFileName() + " is signed by key " + keyId + " at " + signedAt, keyId);
    }

    private static byte[] message(final String sha256, final String fileName, final String time) {
        return (FORMAT + "\n" + sha256 + "\n" + fileName + "\n" + time).getBytes(StandardCharsets.UTF_8);
    }

    public static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(final Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            final var digest = MessageDigest.getInstance("SHA-256");
            final var buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
