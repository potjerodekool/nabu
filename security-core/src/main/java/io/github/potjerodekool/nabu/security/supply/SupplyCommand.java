package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.audit.AuditLog;
import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * {@code nabu security keygen|sign|verify|provenance|signatures}.
 *
 * <pre>
 * keygen     --private &lt;file&gt; --public &lt;file&gt; [--project &lt;dir&gt;]
 * sign       &lt;file&gt; --key &lt;env:NAME | key file&gt; [--project &lt;dir&gt;]
 * sign       &lt;file&gt; --pkcs11 &lt;provider configuration&gt; --alias &lt;name&gt; --pin &lt;env:NAME | keychain:NAME&gt; [--project &lt;dir&gt;]
 * sign       &lt;file&gt; --cosign &lt;env:NAME | key file | KMS reference&gt; [--cosign-password &lt;env:NAME | keychain:NAME&gt;] [--key ...] [--project &lt;dir&gt;]
 * verify     &lt;file&gt; [--sig &lt;file&gt;] [--key &lt;ed25519:... | public key file&gt;]... [--project &lt;dir&gt;]
 * provenance [module] [--project &lt;dir&gt;]
 * </pre>
 *
 * Without {@code --key} {@code verify} trusts the keys of {@code signing.trusted-keys} in the policy. Exit code: 0, 1 (the key pair or the
 * provenance cannot be made, or the file does not verify), 2 (the command line).
 */
public final class SupplyCommand {

    private SupplyCommand() {
    }

    public static int run(final String command, final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                          final Map<String, String> environment, final Instant now, final String toolVersion) {
        try {
            return switch (command) {
                case "keygen" -> keygen(args, out, err);
                case "credential" -> credential(args, out, err, Keychain.system(), SupplyCommand::readHidden);
                case "sign" -> sign(args, out, err, nabuHome, environment, now);
                case "verify" -> verify(args, out, err, nabuHome, environment);
                case "signatures" -> signatures(args, out, err, nabuHome, environment, now);
                default -> provenance(args, out, err, environment, now, toolVersion);
            };
        } catch (final SupplyException | PolicyException | io.github.potjerodekool.nabu.security.tools.ToolException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        }
    }

    /** {@code credential set keychain:NAME}: the secret is typed or piped, never an argument (another process can see those). */
    static int credential(final List<String> args, final PrintStream out, final PrintStream err, final Keychain keychain,
                          final java.util.function.Supplier<String> input) {
        if (args.size() != 2 || !args.get(0).equals("set") || !args.get(1).startsWith("keychain:")) {
            err.println("nabu security credential: set keychain:NAME is the only form; the secret is asked for, or read from the input");
            return 2;
        }
        final var secret = input.get();
        if (secret == null || secret.isBlank()) {
            err.println("nabu security credential: no secret was given");
            return 1;
        }
        KeyFiles.storeSecret(args.get(1).substring("keychain:".length()), secret.strip(), keychain);
        out.println("nabu security: kept the secret as " + args.get(1)
                + " (name it in the policy of the organization or in ~/.nabu/security.toml: credentials.<NAME> = \"" + args.get(1) + "\")");
        return 0;
    }

    private static String readHidden() {
        final var console = System.console();
        if (console != null) {
            final var typed = console.readPassword("secret: ");
            return typed == null ? null : new String(typed);
        }
        try {
            return new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8)).readLine();
        } catch (final java.io.IOException e) {
            throw new SupplyException("cannot read the secret: " + e.getMessage());
        }
    }

    private static int keygen(final List<String> args, final PrintStream out, final PrintStream err) {
        Path privateFile = null;
        String keychainName = null;
        Path publicFile = null;
        Path project = Path.of("").toAbsolutePath();
        for (int i = 0; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--private" -> {
                    final var value = i + 1 < args.size() ? args.get(++i) : null;
                    if (value != null && value.startsWith("keychain:")) {
                        keychainName = value.substring("keychain:".length());
                    } else {
                        privateFile = value == null ? null : Path.of(value).toAbsolutePath();
                    }
                }
                case "--public" -> publicFile = i + 1 < args.size() ? Path.of(args.get(++i)).toAbsolutePath() : null;
                case "--project" -> project = i + 1 < args.size() ? Path.of(args.get(++i)).toAbsolutePath() : project;
                default -> {
                    err.println("nabu security keygen: unknown option " + args.get(i));
                    return 2;
                }
            }
        }
        if (privateFile == null && keychainName == null || publicFile == null) {
            err.println("nabu security keygen: --private <file | keychain:NAME> and --public <file> are required");
            return 2;
        }
        final var publicKey = keychainName == null ? KeyFiles.generate(privateFile, publicFile, project) : KeyFiles.generateInKeychain(keychainName, publicFile, Keychain.system());
        out.println(keychainName == null
                ? "nabu security: wrote the private key to " + privateFile + " (keep it out of the repository) and the public key to " + publicFile
                : "nabu security: kept the private key as keychain:" + keychainName + " (sign with --key keychain:" + keychainName + ") and wrote the public key to " + publicFile);
        out.println("nabu security: key id " + KeyFiles.keyId(publicKey) + "; to trust it, put this in the policy: signing.trusted-keys = [\"" + publicKey + "\"]");
        return 0;
    }

    private static int sign(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                            final Map<String, String> environment, final Instant now) {
        Path file = null;
        String key = null;
        String cosignKey = null;
        String cosignPassword = null;
        Path pkcs11 = null;
        String alias = null;
        String pin = null;
        Path project = Path.of("").toAbsolutePath();
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--key") && i + 1 < args.size()) {
                key = args.get(++i);
            } else if (arg.equals("--pkcs11") && i + 1 < args.size()) {
                pkcs11 = Path.of(args.get(++i));
            } else if (arg.equals("--alias") && i + 1 < args.size()) {
                alias = args.get(++i);
            } else if (arg.equals("--pin") && i + 1 < args.size()) {
                pin = args.get(++i);
            } else if (arg.equals("--cosign") && i + 1 < args.size()) {
                cosignKey = args.get(++i);
            } else if (arg.equals("--cosign-password") && i + 1 < args.size()) {
                cosignPassword = args.get(++i);
            } else if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (!arg.startsWith("-") && file == null) {
                file = Path.of(arg).toAbsolutePath();
            } else {
                err.println("nabu security sign: unknown option " + arg);
                return 2;
            }
        }
        if (pkcs11 == null ? alias != null || pin != null : alias == null || pin == null || key != null) {
            err.println("nabu security sign: --pkcs11 <provider configuration> goes with --alias <name> and --pin <env:NAME | keychain:NAME>, and not with --key");
            return 2;
        }
        if (file == null || key == null && cosignKey == null && pkcs11 == null || cosignKey == null && cosignPassword != null) {
            err.println("nabu security sign: <file> and --key <env:NAME | keychain:NAME | key file>, --pkcs11 <configuration> or --cosign <env:NAME | key file | KMS reference> are required");
            return 2;
        }
        if (!Files.isRegularFile(file)) {
            err.println("nabu security: " + file + " does not exist");
            return 1;
        }
        final var pair = pkcs11 != null ? Pkcs11Keys.load(pkcs11, alias, pin, project, environment)
                : key == null ? null : KeyFiles.loadPrivate(key, project, environment);
        if (cosignKey != null) {
            final boolean requirePinned = Files.exists(project.resolve("project.toml"))
                    && PolicyFiles.load(project, nabuHome, environment).toolsRequirePinned();
            final var bundle = io.github.potjerodekool.nabu.security.tools.CosignSigner.sign(file, cosignKey, cosignPassword, project, nabuHome,
                    requirePinned, environment);
            // which key of a KMS was used is worth knowing and is no secret; a key file or a variable is not named
            final var kms = io.github.potjerodekool.nabu.security.tools.CosignSigner.KMS.keySet().stream().anyMatch(cosignKey::startsWith);
            record(nabuHome, now, file, kms ? "cosign " + cosignKey : "cosign", err);
            out.println("nabu security: signed " + file.getFileName() + " with cosign, nothing published: " + bundle);
            out.println("nabu security: check with: cosign verify-blob --key <public key> --bundle " + bundle.getFileName()
                    + " --rekor-threshold=0 " + file.getFileName());
        }
        if (pair != null) {
            final var signature = Signatures.sign(file, pair, now);
            record(nabuHome, now, file, KeyFiles.keyId(pair.publicKey()), err);
            out.println("nabu security: signed " + file.getFileName() + " with key " + KeyFiles.keyId(pair.publicKey()) + ": " + signature);
            if (pkcs11 != null) {
                // Nabu did not make this key, so this is where its public key is learned
                out.println("nabu security: to trust it, put this in the policy: signing.trusted-keys = [\"" + pair.publicKey() + "\"]");
            }
        }
        return 0;
    }

    /** A signature that was made, in the audit log: the name and hash of the file and the key, never the file or the private key. */
    private static void record(final Path nabuHome, final Instant now, final Path file, final String key, final PrintStream err) {
        final var details = new java.util.LinkedHashMap<String, Object>();
        details.put("file", file.getFileName().toString());
        try {
            details.put("sha256", Signatures.sha256(file));
            details.put("key", key);
            new AuditLog(nabuHome).append(now, List.of(new AuditLog.Event("signature", details)));
        } catch (final IOException e) {
            err.println("nabu security: warning: not written to the audit log: " + e.getMessage());
        }
    }

    private static int verify(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                              final Map<String, String> environment) {
        Path file = null;
        Path signature = null;
        Path project = Path.of("").toAbsolutePath();
        final var keys = new LinkedHashSet<String>();
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--key") && i + 1 < args.size()) {
                keys.add(KeyFiles.readPublic(args.get(++i)));
            } else if (arg.equals("--sig") && i + 1 < args.size()) {
                signature = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (!arg.startsWith("-") && file == null) {
                file = Path.of(arg).toAbsolutePath();
            } else {
                err.println("nabu security verify: unknown option " + arg);
                return 2;
            }
        }
        if (file == null) {
            err.println("nabu security verify: <file> is required");
            return 2;
        }
        final var trusted = new ArrayList<String>(keys);
        final var revoked = new LinkedHashSet<String>();
        if (Files.exists(project.resolve("project.toml"))) {
            final var policy = PolicyFiles.load(project, nabuHome, environment);
            if (keys.isEmpty()) {
                trusted.addAll(policy.trustedKeys());
            }
            revoked.addAll(policy.revokedKeys());   // a revocation of the policy counts also for the keys that are given
        }
        final var result = Signatures.verify(file, signature, new LinkedHashSet<>(trusted), revoked);
        (result.valid() ? out : err).println("nabu security: " + result.status() + ": " + result.message());
        return result.valid() ? 0 : 1;
    }

    /** {@code signatures [--verify [--strict]] [--project <dir>] [--repository <dir>]}: says which artifacts of nabu.lock have a signature (not verified). */
    private static int signatures(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                                  final Map<String, String> environment, final Instant now) {
        boolean verify = false;
        boolean strict = false;
        Path project = Path.of("").toAbsolutePath();
        Path repository = io.github.potjerodekool.nabu.security.tools.ArtifactFiles.defaultRepository();
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--repository") && i + 1 < args.size()) {
                repository = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--verify")) {
                verify = true;
            } else if (arg.equals("--strict")) {
                strict = true;
            } else {
                err.println("nabu security signatures: unknown option " + arg);
                return 2;
            }
        }
        if (strict && !verify) {
            err.println("nabu security signatures: --strict needs --verify");
            return 2;
        }
        if (verify) {
            return verifySignatures(project, repository, strict, out, nabuHome, environment, now);
        }
        final var entries = SignatureReport.of(project, repository);
        if (entries.isEmpty()) {
            out.println("nabu security: no artifacts in nabu.lock of " + project);
            return 0;
        }
        final var counts = new java.util.EnumMap<SignatureReport.State, Integer>(SignatureReport.State.class);
        entries.forEach(e -> counts.merge(e.state(), 1, Integer::sum));
        out.println("nabu security: " + entries.size() + " artifacts in nabu.lock: " + counts.getOrDefault(SignatureReport.State.SIGNATURE, 0)
                + " with a signature of the repository, " + counts.getOrDefault(SignatureReport.State.NONE, 0) + " without, "
                + counts.getOrDefault(SignatureReport.State.UNKNOWN, 0) + " not looked at. Nothing is verified: a signature here only says that the repository has one.");
        for (final var state : List.of(SignatureReport.State.NONE, SignatureReport.State.UNKNOWN)) {
            final var list = entries.stream().filter(e -> e.state() == state).toList();
            if (!list.isEmpty()) {
                out.println(state == SignatureReport.State.NONE ? "Without a signature:" : "Not looked at (cached before the build kept signatures, fetched offline, or not in " + repository + "):");
                list.forEach(e -> out.println("  " + e.purl()));
            }
        }
        return 0;
    }

    /** {@code signatures --verify [--strict]}: checks the signatures that the build kept against the pins of nabu.lock and the keys that were fetched. */
    private static int verifySignatures(final Path project, final Path repository, final boolean strict, final PrintStream out, final Path nabuHome,
                                        final Map<String, String> environment, final Instant now) {
        final var policy = Files.exists(project.resolve("project.toml")) ? PolicyFiles.load(project, nabuHome, environment)
                : io.github.potjerodekool.nabu.security.policy.PolicyResolver.resolve(List.of());
        byte[] keyring = null;
        if (policy.dependencyKeyring() != null) {
            try {
                keyring = Files.readAllBytes(Path.of(policy.dependencyKeyring()));
            } catch (final java.io.IOException e) {
                throw new SupplyException("the keyring dependencies.keyring = " + policy.dependencyKeyring() + " cannot be read: " + e.getMessage());
            }
        }
        final java.util.Set<String> revoked;
        try {
            revoked = RevokedList.all(policy, nabuHome, now);
        } catch (final IllegalArgumentException e) {
            throw new SupplyException(e.getMessage());
        }
        final var today = now.atZone(java.time.ZoneOffset.UTC).toLocalDate();
        final var entries = SignatureCheck.check(project, repository, new KeyStore(nabuHome), keyring,
                policy.signatureExemptions().stream().map(s -> s.exemption()).toList(), today, policy.keyMaxAgeDays(),
                policy.keyPins().stream().map(p -> new io.github.potjerodekool.nabu.security.sbom.LockedPin(p.pin().group(), p.pin().fingerprint())).toList(),
                revoked);
        if (entries.isEmpty()) {
            out.println("nabu security: no artifacts in nabu.lock of " + project);
            return 0;
        }
        final var counts = new java.util.EnumMap<SignatureCheck.State, Integer>(SignatureCheck.State.class);
        entries.forEach(e -> counts.merge(e.state(), 1, Integer::sum));
        final var summary = new StringBuilder();
        for (final var state : SignatureCheck.State.values()) {
            if (counts.containsKey(state)) {
                summary.append(summary.length() == 0 ? "" : ", ").append(counts.get(state)).append(' ').append(state);
            }
        }
        out.println("nabu security: " + entries.size() + " artifacts in nabu.lock: " + summary + ". Checked offline against the pins of nabu.lock and the keys that were fetched.");
        for (final var state : List.of(SignatureCheck.State.BAD, SignatureCheck.State.KEY_STALE, SignatureCheck.State.KEY_MISSING, SignatureCheck.State.NOT_PINNED, SignatureCheck.State.UNSIGNED,
                SignatureCheck.State.UNKNOWN, SignatureCheck.State.NOT_USED, SignatureCheck.State.EXCEPTED)) {
            final var list = entries.stream().filter(e -> e.state() == state).toList();
            if (list.isEmpty()) {
                continue;
            }
            out.println(state + ":");
            final var byGroup = list.stream().collect(java.util.stream.Collectors.groupingBy(SignatureCheck.Entry::group, java.util.TreeMap::new, java.util.stream.Collectors.toList()));
            if (state == SignatureCheck.State.NOT_PINNED || state == SignatureCheck.State.KEY_MISSING) {
                byGroup.forEach((group, items) -> out.println("  " + group + " (" + items.size() + " artifacts): " + items.get(0).detail()));
            } else {
                list.forEach(e -> out.println("  " + e.purl() + ": " + e.detail()));
            }
        }
        final boolean bad = counts.containsKey(SignatureCheck.State.BAD);
        final boolean notClean = entries.stream().anyMatch(SignatureCheck.Entry::problem);
        return bad || (strict && notClean) ? 1 : 0;
    }

    private static int provenance(final List<String> args, final PrintStream out, final PrintStream err, final Map<String, String> environment,
                                  final Instant now, final String toolVersion) {
        Path project = Path.of("").toAbsolutePath();
        String module = null;
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (!arg.startsWith("-") && module == null) {
                module = arg;
            } else {
                err.println("nabu security provenance: unknown option " + arg);
                return 2;
            }
        }
        out.println("nabu security: wrote " + Provenance.write(project, module, toolVersion, now, environment));
        return 0;
    }
}
