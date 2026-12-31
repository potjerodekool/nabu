package io.github.potjerodekool.nabu.security.policy;

import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.Severity;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The configuration that applies, after the layers have been put together: for every setting its value and where it comes from. The
 * values have the types of their settings ({@code Boolean}, {@link Profile}, a set of {@link Severity}, {@code Integer}, a set of
 * role names, a text for a credential).
 */
public final class EffectivePolicy {

    /** An exception together with the layer that it was in. */
    public record SourcedExemption(Exemption exemption, Origin origin) {
    }

    /** An exception to the check of signatures together with the layer that it was in. */
    public record SourcedSignatureExemption(SignatureExemption exemption, Origin origin) {
    }

    /** A pinned key of the policy together with the layer that it was in. */
    public record SourcedKeyPin(KeyPin pin, Origin origin) {
    }

    private final List<SourcedSignatureExemption> signatureExemptions;
    private final List<SourcedKeyPin> keyPins;
    private final Map<String, Object> values;
    private final Map<String, Origin> origins;
    private final List<SourcedExemption> exemptions;

    EffectivePolicy(final Map<String, Object> values, final Map<String, Origin> origins, final List<SourcedExemption> exemptions,
                    final List<SourcedSignatureExemption> signatureExemptions, final List<SourcedKeyPin> keyPins) {
        this.signatureExemptions = List.copyOf(signatureExemptions);
        this.keyPins = List.copyOf(keyPins);
        this.values = new TreeMap<>(values);
        this.origins = new TreeMap<>(origins);
        this.exemptions = List.copyOf(exemptions);
    }

    /** The keys that have a value, in alphabetical order. */
    public Set<String> keys() {
        return values.keySet();
    }

    public Object get(final String key) {
        if (!values.containsKey(key)) {
            throw new IllegalArgumentException("no such setting: " + key);
        }
        return values.get(key);
    }

    public Origin origin(final String key) {
        final var origin = origins.get(key);
        if (origin == null) {
            throw new IllegalArgumentException("no such setting: " + key);
        }
        return origin;
    }

    public Profile profile() {
        return (Profile) get("profile");
    }

    public boolean enabled(final String analysis) {
        return (Boolean) get("analysis." + analysis);
    }

    @SuppressWarnings("unchecked")
    public Set<Severity> blockOn(final GatePhase phase) {
        return (Set<Severity>) get("gates." + phase.name().toLowerCase(Locale.ROOT) + ".block-on");
    }

    public boolean mandatory(final GatePhase phase) {
        return (Boolean) get("gates." + phase.name().toLowerCase(Locale.ROOT) + ".mandatory");
    }

    /** The supplier of the product, for the SBOM, or null. */
    public String sbomSupplier() {
        return (String) get("sbom.supplier");
    }

    /** True if a vulnerability that is known to be exploited blocks in this phase, whatever its severity. */
    public boolean blockExploited(final GatePhase phase) {
        return (Boolean) get("gates." + phase.name().toLowerCase(Locale.ROOT) + ".block-exploited");
    }

    /** {@code gates.deployment.require-<what>}: signature, sbom or provenance. */
    public boolean requireDeployment(final String what) {
        return (Boolean) get("gates.deployment.require-" + what);
    }

    public boolean requireSbom() {
        return (Boolean) get("gates.release.require-sbom");
    }

    public boolean requireSignature() {
        return (Boolean) get("gates.release.require-signature");
    }

    public boolean requireProvenance() {
        return (Boolean) get("gates.release.require-provenance");
    }

    /** True if the release gate needs a result of {@code nabu reproduce} that says the jar is reproducible. */
    /** The hardening properties that the native executables of a release must have; empty if none. */
    @SuppressWarnings("unchecked")
    public Set<String> requireHardening() {
        return (Set<String>) get("gates.release.require-hardening");
    }

    /** What {@code nabu security fix --apply --auto} may change: {@code "none"} or {@code "patch"}. */
    public String remediationAuto() {
        return (String) get("remediation.auto");
    }

    public boolean requireReproducible() {
        return (Boolean) get("gates.release.require-reproducible");
    }

    /** True if the release gate needs a result of {@code nabu reproduce --native} that says a native executable is reproducible. */
    public boolean requireReproducibleNative() {
        return (Boolean) get("gates.release.require-reproducible-native");
    }

    /** The prefixes of the repository urls that may be used; empty if every repository may. */
    @SuppressWarnings("unchecked")
    public Set<String> allowedRepositories() {
        return (Set<String>) get("dependencies.allowed-repositories");
    }

    /** The public keys ({@code ed25519:<base64>} or {@code ecdsa-p256:<base64>}) whose signatures count; empty if there are none. */
    @SuppressWarnings("unchecked")
    public Set<String> trustedKeys() {
        return (Set<String>) get("signing.trusted-keys");
    }

    /** Keys ({@code ed25519:<base64>} or a key id) that are not trusted, besides those that come with Nabu; a lower layer may add, never remove one. */
    @SuppressWarnings("unchecked")
    public Set<String> revokedKeys() {
        return (Set<String>) get("signing.revoked-keys");
    }

    /** Whether an ordinary build runs the expensive checks too (the external tools), not only {@code analyze}, {@code gate} and the release. */
    public boolean buildFull() {
        return (Boolean) get("gates.build.full");
    }

    /** The ids of the installed tools that provide an analysis ({@code sast}, {@code secrets}, {@code license-scan}); a lower layer may add tools, never remove one. */
    @SuppressWarnings("unchecked")
    public Set<String> toolsFor(final String analysis) {
        return (Set<String>) get("tools." + analysis);
    }

    /**
     * The configuration file (absolute path) that the policy gives to a tool ({@code tools.config.<id>}), or null. The tool is run with it instead of
     * what the project has; a lower layer may not change one that a higher layer gave.
     */
    public String toolConfig(final String id) {
        return (String) values.get("tools.config." + id);
    }

    /** True if the tools must work without the network (the default). */
    public boolean toolsOffline() {
        return (Boolean) get("tools.offline");
    }

    /** True if a tool that the policy names must be pinned in {@code nabu.tools.lock}. */
    public boolean toolsRequirePinned() {
        return (Boolean) get("tools.require-pinned");
    }

    /**
     * False if a tool that reads build files (OSV-Scanner and {@code pom.xml}) looks at what is written in them only, and does not ask a
     * repository what those dependencies depend on. A lower layer may only turn it on where a higher one has set it.
     */
    public boolean toolsResolveTransitive() {
        return (Boolean) get("tools.resolve-transitive");
    }

    /** How old (in days) the list of revoked tools of a community catalog may be for a tool of it to run in a gate; a lower layer may only make it smaller. */
    public int toolsRevocationMaxAgeDays() {
        return (Integer) get("tools.revocation-max-age-days");
    }

    /** The keys that a plugin whose code reads tool output must be signed with (OpenPGP fingerprint or Nabu key); empty: any key that is trusted for it. */
    @SuppressWarnings("unchecked")
    public Set<String> adapterKeys() {
        return (Set<String>) get("tools.adapter-keys");
    }

    /** Public keys ({@code ed25519:<base64>}) of publishers whose catalogs count as verified at most, besides those of the keyring that comes with Nabu; a lower layer may only narrow it. */
    @SuppressWarnings("unchecked")
    public Set<String> publisherKeys() {
        return (Set<String>) get("tools.publisher-keys");
    }

    /** True if the configuration that the policy gives a tool must have a valid signature ({@code <file>.nabu-sig}) of a trusted key. */
    public boolean toolsRequireSignedConfig() {
        return (Boolean) get("tools.require-signed-config");
    }

    public int maxVulnerabilityDataAgeDays() {
        return (Integer) get("vulnerability-data.max-age-days");
    }

    public int maxExceptionDays() {
        return (Integer) get("exception-policy.max-days");
    }

    @SuppressWarnings("unchecked")
    public Set<String> approverRoles() {
        return (Set<String>) get("exception-policy.approver-roles");
    }

    /** What is done with the OpenPGP signatures of dependencies; {@link SignatureMode#OFF} unless the policy says otherwise. */
    public SignatureMode requireDependencySignature() {
        return (SignatureMode) get("dependencies.require-signature");
    }

    /**
     * How old (in days) the data of a key in the key store may be for a signature that it verifies to count: a revocation that the key has had since is only known after
     * {@code nabu security deps keys refresh}, and the build is offline. A lower layer may only make it smaller.
     */
    public int keyMaxAgeDays() {
        return (Integer) get("dependencies.key-max-age-days");
    }

    /**
     * The primary keys (full fingerprints, lower case) that the organization has withdrawn its trust from: a signature by one of them counts for nothing, also when the key data in the
     * key store is older than its revocation and whoever pinned it. A lower layer can add to the list, not take from it.
     */
    @SuppressWarnings("unchecked")
    public Set<String> revokedDependencyKeys() {
        return (Set<String>) get("dependencies.revoked-keys");
    }

    /**
     * The file with more keys that the organization has withdrawn its trust from ({@link RevokedKeysFile}), or null; read relative to the policy file that names it. A lower layer
     * cannot name another file. {@link RevokedKeysFile#all} has the keys of the list and of the file together.
     */
    public String revokedDependencyKeysFile() {
        return (String) get("dependencies.revoked-keys-file");
    }

    /** The address of the signed revocation list of the organization ({@link RevokedKeysFile}), or null; https. A lower layer cannot name another one. */
    public String revokedDependencyKeysUrl() {
        return (String) get("dependencies.revoked-keys-url");
    }

    /** The full fingerprint of the key that signs the list at {@code dependencies.revoked-keys-url}, or null; the list counts only with a signature of this key. */
    public String revokedDependencyKeysSigner() {
        return (String) get("dependencies.revoked-keys-signer");
    }

    /** How old (in days) the fetched list may be before the gate says that it cannot tell; a lower layer may only shorten it. */
    public int revokedDependencyKeysMaxAgeDays() {
        return (Integer) get("dependencies.revoked-keys-max-age-days");
    }

    /** The file with the public keys of the organization (an absolute path), or null: then keys come from the key store only. */
    public String dependencyKeyring() {
        return (String) get("dependencies.keyring");
    }

    /**
     * The keys that the organization and the project pin for groups in their policy ({@code [[security.dependencies.signature-keys]]}), in addition to the {@code pin} lines of
     * {@code nabu.lock}: a signature counts if a key of either verifies it.
     */
    public List<SourcedKeyPin> keyPins() {
        return keyPins;
    }

    /** The exceptions to {@code dependencies.require-signature} of the organization and the project, in the order of the layers and the files. */
    public List<SourcedSignatureExemption> signatureExemptions() {
        return signatureExemptions;
    }

    /** The exceptions of the organization and the project, in the order of the layers and the files. */
    public List<SourcedExemption> exemptions() {
        return exemptions;
    }

    /** One line per setting, {@code key = value  # where it comes from}, for {@code nabu security config effective}. */
    public String describe() {
        final var lines = new ArrayList<String>();
        var width = 0;
        for (final var key : values.keySet()) {
            width = Math.max(width, key.length() + 3 + Settings.show(values.get(key)).length());
        }
        for (final var key : values.keySet()) {
            final var left = key + " = " + Settings.show(values.get(key));
            lines.add(left + " ".repeat(width - left.length()) + "  # " + origins.get(key));
        }
        for (final var sourced : exemptions) {
            final var e = sourced.exemption();
            lines.add("exception " + e.fingerprint().substring(0, 12) + " scope " + e.scope() + " until " + e.expires() + " owner " + e.owner()
                    + "  # " + sourced.origin());
        }
        for (final var sourced : signatureExemptions) {
            final var e = sourced.exemption();
            lines.add("signature exception " + e.artifact() + " until " + e.expires() + " owner " + e.owner() + "  # " + sourced.origin());
        }
        for (final var sourced : keyPins) {
            lines.add("signature key " + sourced.pin().group() + " " + sourced.pin().fingerprint() + "  # " + sourced.origin());
        }
        return String.join("\n", lines) + "\n";
    }
}
