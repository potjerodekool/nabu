package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * {@code nabu security keygen|sign|verify|provenance}.
 *
 * <pre>
 * keygen     --private &lt;file&gt; --public &lt;file&gt; [--project &lt;dir&gt;]
 * sign       &lt;file&gt; --key &lt;env:NAME | key file&gt; [--project &lt;dir&gt;]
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
                case "sign" -> sign(args, out, err, environment, now);
                case "verify" -> verify(args, out, err, nabuHome, environment);
                default -> provenance(args, out, err, environment, now, toolVersion);
            };
        } catch (final SupplyException | PolicyException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        }
    }

    private static int keygen(final List<String> args, final PrintStream out, final PrintStream err) {
        Path privateFile = null;
        Path publicFile = null;
        Path project = Path.of("").toAbsolutePath();
        for (int i = 0; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--private" -> privateFile = i + 1 < args.size() ? Path.of(args.get(++i)).toAbsolutePath() : null;
                case "--public" -> publicFile = i + 1 < args.size() ? Path.of(args.get(++i)).toAbsolutePath() : null;
                case "--project" -> project = i + 1 < args.size() ? Path.of(args.get(++i)).toAbsolutePath() : project;
                default -> {
                    err.println("nabu security keygen: unknown option " + args.get(i));
                    return 2;
                }
            }
        }
        if (privateFile == null || publicFile == null) {
            err.println("nabu security keygen: --private <file> and --public <file> are required");
            return 2;
        }
        final var publicKey = KeyFiles.generate(privateFile, publicFile, project);
        out.println("nabu security: wrote the private key to " + privateFile + " (keep it out of the repository) and the public key to " + publicFile);
        out.println("nabu security: key id " + KeyFiles.keyId(publicKey) + "; to trust it, put this in the policy: signing.trusted-keys = [\"" + publicKey + "\"]");
        return 0;
    }

    private static int sign(final List<String> args, final PrintStream out, final PrintStream err, final Map<String, String> environment,
                            final Instant now) {
        Path file = null;
        String key = null;
        Path project = Path.of("").toAbsolutePath();
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--key") && i + 1 < args.size()) {
                key = args.get(++i);
            } else if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (!arg.startsWith("-") && file == null) {
                file = Path.of(arg).toAbsolutePath();
            } else {
                err.println("nabu security sign: unknown option " + arg);
                return 2;
            }
        }
        if (file == null || key == null) {
            err.println("nabu security sign: <file> and --key <env:NAME | key file> are required");
            return 2;
        }
        if (!Files.isRegularFile(file)) {
            err.println("nabu security: " + file + " does not exist");
            return 1;
        }
        final var pair = KeyFiles.loadPrivate(key, project, environment);
        final var signature = Signatures.sign(file, pair, now);
        out.println("nabu security: signed " + file.getFileName() + " with key " + KeyFiles.keyId(pair.publicKey()) + ": " + signature);
        return 0;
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
