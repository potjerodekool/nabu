package io.github.potjerodekool.nabu.security.policy;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@code nabu security ...}. For now: {@code nabu security config effective [--project <dir>]}, which prints every setting with the layer,
 * the file and the line that it comes from. The cli calls {@link #run} by reflection, as it does for the build commands.
 *
 * <p>The home of Nabu is {@code ~/.nabu} (the files {@code org-policy.toml} and {@code security.toml}); the organization file can be
 * named by {@code NABU_SECURITY_POLICY}.
 */
public final class SecurityCommand {

    private SecurityCommand() {
    }

    /** @param args the arguments after {@code security}; @return the exit code: 0, 1 (a policy that cannot be used) or 2 (the command line) */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err) {
        return run(args, out, err, Path.of(System.getProperty("user.home"), ".nabu"), System.getenv());
    }

    static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                   final java.util.Map<String, String> environment) {
        if (args.size() >= 2 && args.get(0).equals("config") && args.get(1).equals("effective")) {
            Path project = Path.of("").toAbsolutePath();
            final var options = args.subList(2, args.size());
            for (int i = 0; i < options.size(); i++) {
                if (options.get(i).equals("--project") && i + 1 < options.size()) {
                    project = Path.of(options.get(++i)).toAbsolutePath();
                } else {
                    err.println("nabu security: unknown option " + options.get(i));
                    err.println(usage());
                    return 2;
                }
            }
            try {
                out.print(PolicyFiles.load(project, nabuHome, environment).describe());
                return 0;
            } catch (final PolicyException e) {
                err.println("nabu security: " + e.getMessage());
                return 1;
            }
        }
        if (!args.isEmpty() && List.of("keygen", "credential", "sign", "verify", "provenance", "signatures").contains(args.get(0))) {
            return io.github.potjerodekool.nabu.security.supply.SupplyCommand.run(args.get(0), args.subList(1, args.size()), out, err, nabuHome,
                    environment, java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), nabuVersion());
        }
        if (!args.isEmpty() && (args.get(0).equals("gate") || args.get(0).equals("status"))) {
            return io.github.potjerodekool.nabu.security.gate.GateCommand.run(args.get(0), args.subList(1, args.size()), out, err, nabuHome,
                    environment, java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), nabuVersion());
        }
        if (!args.isEmpty() && (args.get(0).equals("update") || args.get(0).equals("scan"))) {
            return io.github.potjerodekool.nabu.security.osv.VulnerabilityCommand.run(args.get(0), args.subList(1, args.size()), out, err,
                    nabuHome, environment, io.github.potjerodekool.nabu.security.osv.Fetcher.http(),
                    java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), nabuVersion());
        }
        if (!args.isEmpty() && args.get(0).equals("tools")) {
            return io.github.potjerodekool.nabu.security.tools.ToolsCommand.run(args.subList(1, args.size()), out, err, nabuHome, environment,
                    io.github.potjerodekool.nabu.security.osv.Fetcher.http(), io.github.potjerodekool.nabu.security.tools.ToolRuntimes.fromEnvironment(environment),
                    io.github.potjerodekool.nabu.security.tools.Installer.currentPlatform(), java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS),
                    nabuVersion(), io.github.potjerodekool.nabu.security.tools.OfficialKeys.keys());
        }
        if (!args.isEmpty() && args.get(0).equals("deps")) {
            if (args.size() >= 2 && args.get(1).equals("keys")) {
                return io.github.potjerodekool.nabu.security.supply.KeysCommand.run(args.subList(2, args.size()), out, err, nabuHome,
                        io.github.potjerodekool.nabu.security.supply.KeyServer.http(), environment);
            }
            err.println("nabu security deps: only \"keys\" is known");
            err.println(usage());
            return 2;
        }
        if (!args.isEmpty() && args.get(0).equals("fix")) {
            return io.github.potjerodekool.nabu.security.remediation.FixCommand.run(args.subList(1, args.size()), out, err, nabuHome, environment);
        }
        if (!args.isEmpty() && args.get(0).equals("audit")) {
            return io.github.potjerodekool.nabu.security.audit.AuditCommand.run(args.subList(1, args.size()), out, err, nabuHome);
        }
        if (!args.isEmpty() && args.get(0).equals("sbom")) {
            return sbom(args.subList(1, args.size()), out, err, nabuHome, environment);
        }
        if (!args.isEmpty() && args.get(0).equals("vex")) {
            return vex(args.subList(1, args.size()), out, err, nabuHome, environment);
        }
        if (args.isEmpty() || args.get(0).equals("--help") || args.get(0).equals("-h") || args.get(0).equals("help")) {
            out.println(usage());
            return args.isEmpty() ? 2 : 0;
        }
        err.println("nabu security: unknown command: " + String.join(" ", args));
        err.println(usage());
        return 2;
    }

    /** {@code nabu security sbom [module] [--project <dir>] [--native] [--format cyclonedx|spdx] [--output <file>]}. */
    private static int sbom(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final Map<String, String> environment) {
        Path project = Path.of("").toAbsolutePath();
        Path output = null;
        String module = null;
        boolean nativeExecutable = false;
        boolean spdx = false;
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--output") && i + 1 < args.size()) {
                output = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--native")) {
                nativeExecutable = true;
            } else if (arg.equals("--format") && i + 1 < args.size() && (args.get(i + 1).equals("cyclonedx") || args.get(i + 1).equals("spdx"))) {
                spdx = args.get(++i).equals("spdx");
            } else if (!arg.startsWith("-") && module == null) {
                module = arg;
            } else {
                err.println("nabu security: unknown option " + arg);
                err.println(usage());
                return 2;
            }
        }
        try {
            final var version = nabuVersion();
            String supplier = null;
            if (java.nio.file.Files.exists(project.resolve("project.toml"))) {
                try {
                    supplier = PolicyFiles.load(project, nabuHome, environment).sbomSupplier();
                } catch (final PolicyException e) {
                    err.println("nabu security: the supplier of the policy is not in the SBOM, the policy cannot be read: " + e.getMessage());
                }
            }
            final var generated = io.github.potjerodekool.nabu.security.sbom.SbomGenerator.generate(project, module,
                    new io.github.potjerodekool.nabu.security.sbom.SbomGenerator.Options(version, timestamp(System.getenv()), nativeExecutable,
                            System.getProperty("os.name", "")).withSupplier(supplier));
            // with dependencies.require-signature on, the SBOM says per component what was found about its signature; without, it is as it always was
            var annotated = generated;
            if (java.nio.file.Files.exists(project.resolve("project.toml"))) {
                try {
                    annotated = io.github.potjerodekool.nabu.security.gate.SignatureGate.annotate(generated, io.github.potjerodekool.nabu.security.gate.SignatureGate.entries(project,
                            nabuHome, PolicyFiles.load(project, nabuHome, environment), timestamp(System.getenv())));
                } catch (final PolicyException e) {
                    err.println("nabu security: the signatures are not in the SBOM, the policy cannot be read: " + e.getMessage());
                }
            }
            final var bom = annotated;
            final var json = spdx ? io.github.potjerodekool.nabu.security.sbom.Spdx.write(bom) : io.github.potjerodekool.nabu.security.sbom.CycloneDx.write(bom);
            if (output == null) {
                out.print(json);
            } else {
                java.nio.file.Files.createDirectories(output.toAbsolutePath().getParent());
                java.nio.file.Files.writeString(output, json);
                out.println("nabu security: wrote " + output + " (" + bom.components().size() + " components"
                        + (bom.incompleteComponents().isEmpty() ? "" : ", " + bom.incompleteComponents().size() + " incomplete") + ")");
            }
            return 0;
        } catch (final io.github.potjerodekool.nabu.security.sbom.SbomException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        } catch (final java.io.IOException e) {
            err.println("nabu security: cannot write the SBOM: " + e.getMessage());
            return 1;
        }
    }

    /** {@code nabu security vex [module | --sbom <file>] [--project <dir>] [--statements <file>] [--output <file>]}. */
    private static int vex(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                           final Map<String, String> environment) {
        Path project = Path.of("").toAbsolutePath();
        Path statements = null;
        Path output = null;
        String module = null;
        Path sbom = null;
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--sbom") && i + 1 < args.size()) {
                sbom = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--statements") && i + 1 < args.size()) {
                statements = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--output") && i + 1 < args.size()) {
                output = Path.of(args.get(++i)).toAbsolutePath();
            } else if (!arg.startsWith("-") && module == null) {
                module = arg;
            } else {
                err.println("nabu security: unknown option " + arg);
                return 2;
            }
        }
        if (sbom != null && module != null) {
            err.println("nabu security: with --sbom the stored SBOM says what is used: give no module");
            return 2;
        }
        final var file = statements != null ? statements : project.resolve(io.github.potjerodekool.nabu.security.sbom.Vex.FILE);
        try {
            final var about = new java.util.LinkedHashMap<String, String>();
            final io.github.potjerodekool.nabu.security.sbom.Bom bom;
            if (sbom == null) {
                bom = io.github.potjerodekool.nabu.security.sbom.SbomGenerator.generate(project, module,
                        new io.github.potjerodekool.nabu.security.sbom.SbomGenerator.Options(nabuVersion(), timestamp(System.getenv()), false, ""));
            } else {
                bom = io.github.potjerodekool.nabu.security.sbom.SbomReader.read(sbom);
                final var signature = io.github.potjerodekool.nabu.security.osv.VulnerabilityCommand.signatureOf(sbom,
                        PolicyFiles.load(project, nabuHome, environment));
                about.put("nabu:vex.sbom", sbom.getFileName() + ", sha256 " + io.github.potjerodekool.nabu.security.audit.AuditLog.sha256(java.nio.file.Files.readString(sbom)));
                about.put("nabu:vex.sbom.signature", signature);
            }
            // the date of the document: that of the SBOM of the project, but now for a stored one, which is older than what is said about it
            final var document = io.github.potjerodekool.nabu.security.sbom.Vex.write(bom, io.github.potjerodekool.nabu.security.sbom.Vex.read(file),
                    sbom == null ? bom.timestamp() : timestamp(System.getenv()), about);
            for (final var unused : document.unused()) {
                err.println("nabu security: not exported: the statement about " + unused.vulnerability() + " is for " + unused.component()
                        + ", which " + (sbom == null ? "this module does not use" : "the SBOM does not have"));
            }
            if (output == null) {
                out.print(document.json());
            } else {
                java.nio.file.Files.createDirectories(output.toAbsolutePath().getParent());
                java.nio.file.Files.writeString(output, document.json());
                out.println("nabu security: wrote " + output + " (" + document.statements() + " statements)");
            }
            return 0;
        } catch (final io.github.potjerodekool.nabu.security.sbom.SbomException | PolicyException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        } catch (final java.io.IOException e) {
            err.println("nabu security: cannot write the VEX document: " + e.getMessage());
            return 1;
        }
    }

    /** {@code SOURCE_DATE_EPOCH} (seconds) if it is set, so that builds can be reproducible; otherwise now, to the second. */
    static java.time.Instant timestamp(final java.util.Map<String, String> environment) {
        final var epoch = environment.get("SOURCE_DATE_EPOCH");
        if (epoch != null && epoch.matches("\\d{1,12}")) {
            return java.time.Instant.ofEpochSecond(Long.parseLong(epoch));
        }
        return java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    }

    private static String nabuVersion() {
        return resolveVersion(System.getProperty("nabu.version"), SecurityCommand.class.getPackage().getImplementationVersion());
    }

    /**
     * The version of this Nabu: the launcher gives it as {@code -Dnabu.version} (the jars have no {@code Implementation-Version}), else the manifest, else {@code unknown}.
     * It decides which release a catalog is fetched from, so a version that is not known must never look like one.
     */
    static String resolveVersion(final String property, final String manifest) {
        if (property != null && !property.isBlank() && !property.equals("unknown")) {
            return property;
        }
        return manifest == null || manifest.isBlank() ? "unknown" : manifest;
    }

    static String usage() {
        return """
                Usage: nabu security <command>

                  config effective [--project <dir>]   the settings that apply, each with the layer, file and line it comes from
                  analyze [--project <dir>] [--module <name>] [--data <dir>] [--offline]
                                                       builds, then runs the whole build gate, the external tools too: for a commit and CI
                  gate build|release [--project <dir>] [--module <name>] [--data <dir>]
                  gate build [--lock <lock file>...] [--sbom <sbom>...] [--project <dir>] [--data <dir>]
                  gate deployment [--artifacts <dir>] [--manifests <dir>] [--project <dir>] [--data <dir>]
                                                       runs a gate on its own; exit code 1 if it blocks (nabu build does this itself)
                  fix [--plan | --apply [--major | --auto]] [--project <dir>] [--module <name>] [--data <dir>]
                                       the lowest versions that are not vulnerable; --apply writes them, builds and tests
                  audit verify         checks the chain of the audit log (~/.nabu/security/audit.jsonl)
                  vex [module | --sbom <file>] [--project <dir>] [--statements <file>] [--output <file>]
                                                       CycloneDX VEX from nabu.vex.toml (sign it with: nabu security sign <file>)
                  keygen --private <file | keychain:NAME> --public <file>
                                       a new Ed25519 key pair (the private key outside the project, or in the keychain of the system)
                  credential set keychain:NAME
                                       keeps a secret that a tool needs (asked for or piped in, never an argument) in the keychain of the system
                  sign <file> --key <env:NAME | keychain:NAME | key file>
                  sign <file> --pkcs11 <provider configuration> --alias <name> --pin <env:NAME | keychain:NAME>
                                                       the same with an ECDSA P-256 key on a hardware token (PKCS#11)
                  sign <file> --cosign <env:NAME | key file | KMS reference> [--cosign-password <env:NAME | keychain:NAME>]
                                                       <file>.sigstore.json by the installed cosign; nothing is published
                                       writes <file>.nabu-sig
                  verify <file> [--sig <file>] [--key <ed25519:... | file>]...
                                                       checks it against the keys given, or signing.trusted-keys of the policy
                  provenance [module] [--project <dir>]     writes target/nabu/security/<module>.provenance.json
                  signatures [--verify [--strict]] [--project <dir>] [--repository <dir>]
                                                       which artifacts of nabu.lock came with a PGP signature (.asc) of their repository; not verified
                  tools [list] | search <text> | install <id> [--version <v>] [--accept-unverified <sha256>] | uninstall <id> | update [id] | run <id> | pin [id...] | unpin <id> | catalog [--url <https url>] | check [id] [--run-unisolated]
                       [--catalog <file>] [--key <ed25519:... | file>] [--project <dir>]
                                                       external tools from a catalog (hash checked, in ~/.nabu/tools); run <id> shows what one finds;
                                                       pin writes the installed versions to nabu.tools.lock of the project;
                                                       catalog fetches the signed catalog of this Nabu release (only if the signature is valid for a trusted key)
                  deps keys list | fetch <fingerprint> | pin <group> <fingerprint> [--accept <fingerprint>] | unpin <group> | refresh [<fingerprint>] | suggest | revocations
                       [--keyserver <https url>] [--from <file>] [--project <dir>]
                                                       which OpenPGP key may sign what a group publishes: keys are fetched by their full fingerprint, nothing
                                                       is trusted until pinned in nabu.lock (--accept); only fetch and refresh use the network (nabu security deps keys for more)
                  status [--project <dir>]             the result of the last gate
                  update --source <name> (--from <zip|dir|file> | --url <https url>) [--ecosystem <e>] | --remove-source <name>
                                     advisories of a vendor or your own (OSV format), next to the data of OSV
                  update [--ecosystem maven|npm|crates.io|pypi|go]... [--from <zip|dir|file>] [--url <https url>] [--sha256 <hex>] [--data <dir>]
                                                       fetches the OSV data of Maven (uses the network, and not with --from; so does tools install)
                  scan [module] [--project <dir>] [--data <dir>] [--native] [--format json|sarif] [--output <file>]
                                                       matches the components of the lock against the data, offline; says if the data is
                                                       missing or too old (then the result is INCOMPLETE, not a pass)
                  scan --sbom <file> | --lock <lock file> [--data <dir>] [--format json|sarif] [--output <file>]
                                                       the same for a stored SBOM or a lock file, without a Nabu project
                  sbom [module] [--project <dir>] [--native] [--format cyclonedx|spdx] [--output <file>]
                                                       the CycloneDX SBOM of a module, made from nabu.lock; --native adds what is linked
                                                       into an executable (also when module.toml has [native]); SOURCE_DATE_EPOCH sets the time
                """;
    }
}
