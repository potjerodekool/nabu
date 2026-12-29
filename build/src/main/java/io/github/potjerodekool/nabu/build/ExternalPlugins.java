package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.RepositoryCredentials;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.nabu.security.pgp.PgpKeys;
import io.github.potjerodekool.nabu.security.pgp.PgpVerifier;
import io.github.potjerodekool.nabu.security.policy.EffectivePolicy;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.policy.PolicyResolver;
import io.github.potjerodekool.nabu.security.supply.KeyStore;
import io.github.potjerodekool.nabu.security.supply.RevokedList;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The compiler plugins of a build that is not {@code nabu build}, such as the Maven plugin: that build resolves Maven artifacts itself, and asks
 * here where a plugin of the marketplace is, and whether what it resolved may run.
 * <p>
 * Such a build has no {@code nabu.lock}, so nothing is trusted on first use: the keys are the ones that the build names (and the ones that the
 * security policy pins), a plugin of another key is refused. Revoked keys of the policy apply.
 */
public final class ExternalPlugins {

    /**
     * Where a plugin of the marketplace is: a Maven artifact in {@code repositoryUrl}, or, from a GitHub release, the jars that were downloaded
     * and checked ({@code groupId} and the rest are then null).
     */
    public record Located(String repositoryUrl, String groupId, String artifactId, List<Path> jars) {
    }

    private final Path nabuHome;
    private final Map<String, String> environment;
    private final Transport transport;
    private final Map<String, Set<String>> keys = new LinkedHashMap<>();
    private final Path keyring;
    private final Set<String> unverified;
    private final boolean offline;
    private final List<String> notices = new ArrayList<>();
    private final Set<String> revoked = new LinkedHashSet<>();

    /**
     * @param projectDirectory where the security policy of the project is looked for
     * @param trustedKeys      {@code name=key}: the name is a group id with the fingerprint of an OpenPGP key, or the id of a plugin from a
     *                         GitHub release with its Nabu key; a name may be given more than once
     * @param keyring          public OpenPGP keys (armored or binary) besides the ones of {@code <nabu home>/keys}, or null
     * @param unverified       {@code groupId:artifactId:version=sha256}: artifacts that are used without a signature, with that content only
     */
    public ExternalPlugins(final Path nabuHome, final Path projectDirectory, final Map<String, String> environment,
                           final List<String> trustedKeys, final Path keyring, final List<String> unverified, final boolean offline) {
        this.nabuHome = nabuHome;
        this.environment = environment;
        this.keyring = keyring;
        this.unverified = Set.copyOf(unverified.stream().map(String::strip).toList());
        this.offline = offline;
        this.transport = new Transport.Default(RepositoryCredentials.load(nabuHome.resolve("settings.toml"), environment));
        for (final String entry : trustedKeys) {
            final int equals = entry.indexOf('=');
            final String name = equals < 0 ? "" : entry.substring(0, equals).strip();
            // the key of Nabu is base64, which may end in "=": only the first one separates
            final String key = equals < 0 ? "" : entry.substring(equals + 1).strip();
            if (name.isEmpty() || key.isEmpty()) {
                throw new BuildException("a trusted key is <group id or plugin id>=<key>, not: " + entry);
            }
            trust(name, key);
        }
        readPolicy(projectDirectory);
    }

    private void trust(final String name, final String key) {
        final String fingerprint = PgpVerifier.normalizeFingerprint(key);
        keys.computeIfAbsent(name, n -> new LinkedHashSet<>()).add(fingerprint == null ? key : fingerprint);
    }

    private void readPolicy(final Path projectDirectory) {
        try {
            final var layers = PolicyFiles.layers(projectDirectory, nabuHome, environment);
            if (layers.isEmpty()) {
                return;
            }
            final EffectivePolicy policy = PolicyResolver.resolve(layers);
            policy.keyPins().forEach(p -> trust(p.pin().group(), p.pin().fingerprint()));
            revoked.addAll(policy.revokedDependencyKeys());
            try {
                revoked.addAll(RevokedList.all(policy, nabuHome, Instant.now()));
            } catch (final RuntimeException e) {
                notices.add("the revocation list of the security policy is not here (" + e.getMessage() + "): only the keys that the policy names count as revoked");
            }
        } catch (final RuntimeException e) {
            throw new BuildException("the security policy cannot be read, so the compiler plugins cannot be checked: " + e.getMessage(), e);
        }
    }

    /** What the user should know, such as a key that was taken from the marketplace. */
    public List<String> notices() {
        return List.copyOf(notices);
    }

    /** Asks the marketplace where version {@code version} of plugin {@code id} is. */
    public Located locate(final String id, final String version) {
        if (offline) {
            throw new BuildException(id + ": the marketplace cannot be asked offline; name the plugin by groupId:artifactId:version instead");
        }
        final var plugin = Marketplace.of(nabuHome.resolve("settings.toml"), environment, transport).plugin(id);
        final var release = plugin.releases().stream().filter(r -> r.version().equals(version)).findFirst()
                .orElseThrow(() -> new BuildException("the marketplace has no checked version " + version + " of " + id));

        if (plugin.source().equals("maven")) {
            if (!plugin.repositoryUrl().startsWith("https://")) {
                throw new BuildException(id + ": the repository of the marketplace is not https: " + plugin.repositoryUrl());
            }
            final String[] ga = plugin.coordinates().split(":");
            if (ga.length != 2) {
                throw new BuildException(id + ": not groupId:artifactId: " + plugin.coordinates());
            }
            keepPublicKey(ga[0], plugin);
            return new Located(plugin.repositoryUrl(), ga[0], ga[1], List.of());
        }

        final Set<String> trusted = keys.getOrDefault(id, Set.of());
        if (!trusted.contains(plugin.lockKey())) {
            throw new BuildException(id + " " + version + " is signed by a key that the build does not trust. The marketplace names " + plugin.lockKey()
                    + "; if that is the key of the publisher, add the trusted key " + id + "=" + plugin.lockKey());
        }
        final var line = new LockFile.LockedPlugin(id, version, "github", plugin.githubRepository(), release.artifactUrl(), plugin.lockKey(), release.sha256());
        return new Located(null, null, null, GitHubPlugin.jars(line, nabuHome.resolve("repository"), transport, false));
    }

    /** Keeps the public key that the marketplace gives, when the build trusts exactly that key for the group: it saves fetching it by hand. */
    private void keepPublicKey(final String group, final Marketplace.Plugin plugin) {
        final String fingerprint = PgpVerifier.normalizeFingerprint(plugin.keyFingerprint());
        if (fingerprint == null || !keys.getOrDefault(group, Set.of()).contains(fingerprint)) {
            return;
        }
        final byte[] data = plugin.publicKey().getBytes(StandardCharsets.UTF_8);
        try {
            final var store = new KeyStore(nabuHome);
            if (store.read(fingerprint) == null && PgpKeys.holds(data, fingerprint)) {
                store.write(fingerprint, PgpKeys.extract(data, fingerprint));
            }
        } catch (final IOException | RuntimeException e) {
            notices.add(plugin.id() + ": the key of the marketplace cannot be kept: " + e.getMessage());
        }
    }

    /** Fails unless one of the jars has a {@code plugin.xml} with this {@code <id>}. */
    public static void checkId(final String id, final List<Path> jars) {
        MarketplaceLock.checkId(id, jars);
    }

    /**
     * Fails unless this artifact may run: a signature by a key that is trusted for its group, or a listed hash.
     *
     * @param signature the {@code .asc} file, or null when the repository has none
     */
    public void verify(final String groupId, final String artifactId, final String version, final Path file, final Path signature) {
        final String name = groupId + ":" + artifactId + ":" + version;
        final String sha256;
        try {
            sha256 = io.github.potjerodekool.nabu.security.supply.Signatures.sha256(file);
        } catch (final IOException e) {
            throw new BuildException(name + ": " + e.getMessage(), e);
        }
        if (unverified.contains(name + "=" + sha256)) {
            return;
        }
        final String exception = " To use it unchecked, list " + name + "=" + sha256;
        if (signature == null) {
            throw new BuildException(name + " is not signed, and a compiler plugin and its libraries run inside the compiler." + exception);
        }
        final Set<String> trusted = keys.getOrDefault(groupId, Set.of());
        if (trusted.isEmpty()) {
            final var issuer = PgpKeys.issuerOf(signature);
            final String claimed = issuer == null ? "" : " The signature says it is made by " + (issuer.fingerprint() == null ? "key id " + issuer.keyId() : issuer.fingerprint())
                    + ": check that with the publisher before you trust it.";
            throw new BuildException(name + ": no key is trusted for " + groupId + "; add the trusted key " + groupId + "=<fingerprint>." + claimed);
        }
        final List<String> problems = new ArrayList<>();
        for (final String fingerprint : trusted) {
            if (revoked.contains(fingerprint)) {
                problems.add(fingerprint + " is revoked by the security policy");
                continue;
            }
            final byte[] data = keyData(fingerprint);
            if (data == null) {
                problems.add("the public key " + fingerprint + " is not here: fetch it with nabu security deps keys fetch " + fingerprint + ", or give a keyring");
                continue;
            }
            final var result = PgpVerifier.verify(file, signature, data, fingerprint);
            if (result.valid()) {
                return;
            }
            problems.add(result.status() + ": " + result.message());
        }
        throw new BuildException(name + ": the signature does not hold: " + String.join("; ", problems));
    }

    private byte[] keyData(final String fingerprint) {
        try {
            if (PgpVerifier.normalizeFingerprint(fingerprint) == null) {
                return null;
            }
            final byte[] stored = new KeyStore(nabuHome).read(fingerprint);
            if (stored != null) {
                return stored;
            }
            if (keyring == null) {
                return null;
            }
            final byte[] ring = Files.readAllBytes(keyring);
            return PgpKeys.holds(ring, fingerprint) ? ring : null;
        } catch (final IOException e) {
            throw new BuildException("the key " + fingerprint + " cannot be read: " + e.getMessage(), e);
        }
    }
}
