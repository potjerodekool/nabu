package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.SupplyException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Signs a file with the installed Cosign, so that who receives it can check it with Cosign alone. The key is Cosign's own ({@code cosign
 * generate-key-pair}) or one in a KMS ({@link #KMS}); Nabu hands Cosign the reference and does not read the key. <b>Nothing is published</b>: the signing configuration that
 * Cosign gets has no transparency log and no timestamp authority.
 *
 * <p>The Cosign that is run is checked as for a scan: not revoked, unchanged since it was installed, verified, and the one that the project pins.
 */
public final class CosignSigner {

    public static final String SUFFIX = ".sigstore.json";

    private static final String NO_LOG = "{\"mediaType\":\"application/vnd.dev.sigstore.signingconfig.v0.2+json\",\"rekorTlogConfig\":{},\"tsaConfig\":{}}";

    private static final String PASSWORD = "COSIGN_PASSWORD";

    /** What a client of a KMS may need to reach it through. */
    private static final List<String> NETWORK = List.of("HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy",
            "SSL_CERT_FILE", "SSL_CERT_DIR");

    /**
     * The key management services that Cosign has built in, by the start of a reference to a key, each with the environment variables that are
     * handed on for it (and for no other). The tool has an empty {@code HOME}, so a login that is kept in a file is named by its variable.
     */
    public static final Map<String, List<String>> KMS = Map.of(
            "awskms://", List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "AWS_REGION", "AWS_DEFAULT_REGION",
                    "AWS_PROFILE", "AWS_SHARED_CREDENTIALS_FILE", "AWS_CONFIG_FILE", "AWS_ROLE_ARN", "AWS_ROLE_SESSION_NAME",
                    "AWS_WEB_IDENTITY_TOKEN_FILE", "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", "AWS_CONTAINER_CREDENTIALS_FULL_URI",
                    "AWS_CONTAINER_AUTHORIZATION_TOKEN", "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", "AWS_STS_REGIONAL_ENDPOINTS",
                    "AWS_ENDPOINT_URL_KMS", "AWS_CA_BUNDLE"),
            "gcpkms://", List.of("GOOGLE_APPLICATION_CREDENTIALS", "GOOGLE_CLOUD_PROJECT", "GCE_METADATA_HOST"),
            "azurekms://", List.of("AZURE_TENANT_ID", "AZURE_CLIENT_ID", "AZURE_CLIENT_SECRET", "AZURE_CLIENT_CERTIFICATE_PATH",
                    "AZURE_CLIENT_CERTIFICATE_PASSWORD", "AZURE_FEDERATED_TOKEN_FILE", "AZURE_AUTHORITY_HOST", "AZURE_ENVIRONMENT",
                    "AZURE_CONFIG_DIR", "IDENTITY_ENDPOINT", "IDENTITY_HEADER", "MSI_ENDPOINT"),
            "hashivault://", List.of("VAULT_ADDR", "VAULT_TOKEN", "VAULT_NAMESPACE", "VAULT_CACERT", "VAULT_CAPATH", "VAULT_CLIENT_CERT",
                    "VAULT_CLIENT_KEY", "TRANSIT_SECRET_ENGINE_PATH"));

    private CosignSigner() {
    }

    /**
     * @param key           {@code env:NAME}, a reference to a key in a KMS, or the path of a key file outside the project
     * @param password      {@code env:NAME} or {@code keychain:NAME}; null to hand on {@code COSIGN_PASSWORD}. Not for a key in a KMS
     * @param requirePinned {@code tools.require-pinned} of the policy
     * @return the bundle that was written, next to the file
     */
    public static Path sign(final Path file, final String key, final String password, final Path project, final Path nabuHome,
                            final boolean requirePinned, final Map<String, String> environment) {
        final var kms = KMS.keySet().stream().filter(key::startsWith).findFirst().orElse(null);
        if (kms != null && password != null) {
            throw new SupplyException("a key in a KMS has no password of cosign");
        }
        final var store = new ToolStore(nabuHome.resolve("tools"));
        final var tool = store.find("cosign");
        if (tool == null) {
            throw new SupplyException("cosign is not installed (nabu security tools install cosign)");
        }
        final var runtime = new LocalProcessRuntime(withPassword(password, environment));
        var problem = new Revocations(store.root()).problem(tool);
        if (problem == null) {
            problem = store.changedSinceInstall(tool);
        }
        if (problem == null && tool.trust().needsIsolation() && !runtime.isolates()) {
            problem = "cosign is not verified and the " + runtime.name() + " runtime does not isolate";
        }
        if (problem == null) {
            problem = ToolPins.read(project).problem(tool, "cosign", Installer.currentPlatform(), requirePinned);
        }
        if (problem != null) {
            throw new SupplyException(problem + "; it was not run");
        }

        final var passed = new ArrayList<String>();
        final String keyArgument;
        if (kms != null) {
            passed.addAll(KMS.get(kms));
            passed.addAll(NETWORK);
            keyArgument = key;
        } else if (key.startsWith("env:")) {
            passed.add(PASSWORD);
            final var name = key.substring(4);
            if (environment.getOrDefault(name, "").isBlank()) {
                throw new SupplyException("the environment variable " + name + " is not set");
            }
            passed.add(name);
            keyArgument = "env://" + name;
        } else {
            final var keyFile = Path.of(key).toAbsolutePath().normalize();
            if (key.contains("://") || key.startsWith("keychain:")) {
                throw new SupplyException("the key of cosign is env:NAME, a key file or a key in a KMS ("
                        + String.join(", ", KMS.keySet().stream().sorted().toList()) + ")");
            }
            if (!Files.isRegularFile(keyFile)) {
                throw new SupplyException("there is no key file " + keyFile);
            }
            passed.add(PASSWORD);
            if (keyFile.startsWith(project.toAbsolutePath().normalize())) {
                throw new SupplyException("the key file is inside the project, where it ends up in the repository: move it outside");
            }
            keyArgument = keyFile.toString();
        }

        Path work = null;
        try {
            work = Files.createTempDirectory("nabu-cosign").toRealPath();
            final var configuration = Files.writeString(work.resolve("no-log.json"), NO_LOG, StandardCharsets.UTF_8);
            final var made = work.resolve("bundle.json");
            final var result = runtime.run(new ToolRuntime.RunRequest(store.executable(tool), List.of("sign-blob", "--key", keyArgument,
                    "--signing-config", configuration.toString(), "--bundle", made.toString(), "--yes", file.toAbsolutePath().toString()),
                    passed, 120, 65536, store.directory(tool.id(), tool.version(), tool.platform()), work, false));
            if (result.timedOut() || result.exitCode() != 0 || !Files.isRegularFile(made)) {
                throw new SupplyException("cosign did not sign " + file.getFileName()
                        + (result.timedOut() ? ": it did not finish" : ": " + result.stderr().strip()));
            }
            final var bundle = file.resolveSibling(file.getFileName() + SUFFIX);
            Files.copy(made, bundle, StandardCopyOption.REPLACE_EXISTING);
            return bundle;
        } catch (final IOException e) {
            throw new SupplyException("cannot sign with cosign: " + e.getMessage());
        } finally {
            if (work != null) {
                ToolStore.deleteTree(work);
            }
        }
    }

    private static Map<String, String> withPassword(final String reference, final Map<String, String> environment) {
        if (reference == null) {
            return environment;
        }
        final var result = new HashMap<>(environment);
        result.put(PASSWORD, KeyFiles.readSecret(reference, environment));
        return result;
    }
}
