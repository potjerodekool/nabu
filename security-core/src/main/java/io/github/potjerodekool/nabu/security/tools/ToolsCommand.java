package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.audit.AuditLog;
import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.osv.Version;
import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.policy.LayerKind;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.SupplyException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * {@code nabu security tools [list] | search <text> | install <id> | uninstall <id> | update [id] | run <id>}.
 *
 * <pre>
 * options: --catalog &lt;file&gt;            (default ~/.nabu/security/catalog.toml)
 *          --key &lt;ed25519:... | file&gt;   a key that may sign the catalog (also those of signing.trusted-keys of the project)
 *          --project &lt;dir&gt;
 * install: [--version &lt;v&gt;] [--accept-unverified &lt;sha256&gt;]
 * check [id]: compares the executables with what was installed and starts their health check; --run-unisolated also starts one that is not verified
 * </pre>
 *
 * Exit code: 0, 1 (it could not be done; the reason is printed), 2 (the command line).
 */
public final class ToolsCommand {

    private ToolsCommand() {
    }

    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final Map<String, String> environment,
                          final Fetcher fetcher, final ToolRuntime runtime, final String platform, final Instant now) {
        return run(args, out, err, nabuHome, environment, fetcher, runtime, platform, now, "0.0.0-dev", OfficialKeys.keys());
    }

    /**
     * @param nabuVersion  the version of this Nabu: {@code catalog} fetches the catalog that was published with it
     * @param officialKeys the keys that sign the official catalog; they count besides the keys of {@code --key} and of the policy
     */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final Map<String, String> environment,
                          final Fetcher fetcher, final ToolRuntime runtime, final String platform, final Instant now, final String nabuVersion,
                          final java.util.Set<String> officialKeys) {
        final var sub = args.isEmpty() ? "list" : args.get(0);
        if (!List.of("list", "search", "install", "uninstall", "update", "run", "pin", "unpin", "catalog", "check", "keyring", "update-data").contains(sub)) {
            err.println("nabu security tools: unknown command " + sub + " (list, search, install, uninstall, update, update-data, run, pin, unpin, catalog, check, keyring)");
            return 2;
        }
        Path catalogFile = nabuHome.resolve("security").resolve("catalog.toml");
        Path project = Path.of("").toAbsolutePath();
        final var keys = new LinkedHashSet<String>();
        final var positional = new java.util.ArrayList<String>();
        String version = null;
        String accept = null;
        String url = null;
        boolean runUnisolated = false;
        for (int i = 1; i < args.size(); i++) {
            final var arg = args.get(i);
            final boolean more = i + 1 < args.size();
            if (arg.equals("--catalog") && more) {
                catalogFile = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--project") && more) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--key") && more) {
                try {
                    keys.add(KeyFiles.readPublic(args.get(++i)));
                } catch (final SupplyException e) {
                    err.println("nabu security tools: " + e.getMessage());
                    return 1;
                }
            } else if (arg.equals("--version") && more) {
                version = args.get(++i);
            } else if (arg.equals("--url") && more) {
                url = args.get(++i);
            } else if (arg.equals("--run-unisolated")) {
                runUnisolated = true;
            } else if (arg.equals("--accept-unverified") && more) {
                accept = args.get(++i);
            } else if (!arg.startsWith("-")) {
                positional.add(arg);
            } else {
                err.println("nabu security tools " + sub + ": unknown option " + arg);
                return 2;
            }
        }
        if (url != null && !sub.equals("catalog")) {
            err.println("nabu security tools " + sub + ": --url is for catalog");
            return 2;
        }
        if (runUnisolated && !sub.equals("check")) {
            err.println("nabu security tools " + sub + ": --run-unisolated is for check");
            return 2;
        }
        final boolean needsId = !sub.equals("list") && !sub.equals("check") && !sub.equals("keyring") && !sub.equals("catalog") && !sub.equals("update") && !sub.equals("pin");
        if (needsId && positional.size() != 1) {
            err.println("nabu security tools " + sub + ": " + (sub.equals("search") ? "a text to search for" : "one tool id") + " is required");
            return 2;
        }
        if ((positional.size() > 1 && !sub.equals("pin")) || (sub.equals("check") && positional.size() > 1) || ((sub.equals("list") || sub.equals("catalog") || sub.equals("keyring")) && !positional.isEmpty())) {
            err.println("nabu security tools " + sub + ": too many arguments");
            return 2;
        }
        final var store = new ToolStore(nabuHome.resolve("tools"));
        try {
            if (sub.equals("uninstall")) {
                final var id = positional.get(0);
                if (!store.remove(id)) {
                    err.println("nabu security: " + id + " is not installed");
                    return 1;
                }
                out.println("nabu security: removed " + id);
                return 0;
            }
            if (sub.equals("check")) {
                return check(positional.isEmpty() ? null : positional.get(0), runUnisolated, store, runtime, out, err);
            }
            final var revoked = new java.util.LinkedHashSet<String>();
            final var policy = Files.exists(project.resolve("project.toml")) ? PolicyFiles.load(project, nabuHome, environment) : null;
            if (policy != null) {
                revoked.addAll(policy.revokedKeys());   // a revocation of the policy counts also for the keys that are given
            }
            if (sub.equals("keyring")) {
                return keyring(policy, officialKeys, revoked, out);
            }
            if (sub.equals("catalog")) {
                if (keys.isEmpty() && policy != null) {
                    keys.addAll(policy.trustedKeys());
                }
                keys.addAll(officialKeys);
                return fetchCatalog(url, nabuVersion, catalogFile, keys, revoked, fetcher, out, err);
            }
            if (sub.equals("pin")) {
                return pin(positional, project, store, platform, policy, out, err);
            }
            if (sub.equals("unpin")) {
                final var pins = ToolPins.read(project);
                if (!pins.pinsTool(positional.get(0))) {
                    err.println("nabu security: " + positional.get(0) + " is not pinned in " + ToolPins.FILE);
                    return 1;
                }
                pins.without(positional.get(0)).write(project);
                out.println("nabu security: " + positional.get(0) + " is no longer pinned");
                return 0;
            }
            if (sub.equals("run")) {
                return runTool(positional.get(0), project, nabuHome, store, runtime, out, err, environment);
            }
            if (sub.equals("update-data")) {
                return updateData(positional.get(0), project, nabuHome, store, runtime, environment, now, out, err);
            }
            if (keys.isEmpty() && policy != null) {
                keys.addAll(policy.trustedKeys());
            }
            keys.addAll(officialKeys);
            final var brought = new SecurityPlugins(project, nabuHome, environment).tools();
            if (!Files.isRegularFile(catalogFile) && brought.isEmpty()) {
                err.println("nabu security: there is no catalog at " + catalogFile + " (give one with --catalog)");
                return 1;
            }
            final var signed = Files.isRegularFile(catalogFile)
                    ? Catalog.load(catalogFile, keys, revoked, Keyring.keys(policy == null ? java.util.Set.of() : policy.publisherKeys()))
                    : Catalog.empty();
            final var revocationNote = new Revocations(store.root()).record(signed, now);
            if (revocationNote != null) {
                err.println("nabu security: note: " + revocationNote);
            }
            final var catalog = signed.with(List.copyOf(brought.keySet()));
            // where a tool that the catalog does not have came from
            final var origins = new LinkedHashMap<String, String>();
            brought.forEach((tool, plugin) -> {
                if (signed.find(tool.id()) == null) {
                    origins.put(tool.id(), SecurityPlugins.CATALOG_KEY + plugin);
                }
            });
            final var installed = new LinkedHashMap<String, String>();
            store.installed().forEach(i -> installed.put(i.id(), i.version()));
            return switch (sub) {
                case "list" -> list(catalog, installed, store, ToolPins.read(project), out);
                case "search" -> search(catalog, positional.get(0), installed, out);
                case "install" -> install(catalog, origins, positional.get(0), version, accept, store, fetcher, runtime, platform, now, ToolPins.read(project), new AuditLog(nabuHome), out, err);
                default -> update(catalog, origins, positional.isEmpty() ? null : positional.get(0), store, fetcher, runtime, platform, now, ToolPins.read(project), new AuditLog(nabuHome), out, err);
            };
        } catch (final ToolException | PolicyException | SupplyException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        }
    }

    /**
     * {@code update-data <id>}: refreshes the data that a tool keeps between runs (the vulnerability database of Dependency-Check). It is <b>the one step that has the network</b>
     * (a run of the tool never has it), and the only one that writes in {@code ~/.nabu/tools-data/<id>}. The key it may need is read from the environment variable that the catalog
     * <b>names</b>, put in the argument {@code {key}} and removed from everything that is shown. A tool that is not verified gets no key and no network: only official and verified tools are
     * updated, and only after the bytes have been compared with what was installed.
     */
    private static int updateData(final String id, final Path project, final Path nabuHome, final ToolStore store, final ToolRuntime runtime, final Map<String, String> environment, final Instant now,
                                  final PrintStream out, final PrintStream err) {
        final var tool = store.find(id);
        if (tool == null) {
            err.println("nabu security: " + id + " is not installed");
            return 1;
        }
        if (tool.data() == null) {
            err.println("nabu security: " + id + " keeps no data (its catalog entry has no data-dir)");
            return 1;
        }
        if (tool.trust().needsIsolation()) {
            err.println("nabu security: " + id + " is not verified; its data is not updated (that step has the network and may have a key)");
            return 1;
        }
        final var revoked = new Revocations(store.root()).problem(tool);
        if (revoked != null) {
            err.println("nabu security: " + revoked + "; it was not run");
            return 1;
        }
        final var changed = store.changedSinceInstall(tool);
        if (changed != null) {
            err.println("nabu security: " + id + ": " + changed + "; it was not run");
            return 1;
        }
        String key = null;
        if (tool.data().keyEnv() != null) {
            final var name = tool.data().keyEnv();
            final var reference = credential(name, project, nabuHome, environment, err);
            key = reference == null ? environment.get(name) : KeyFiles.readSecret(reference, environment);
            if (key == null || key.isBlank()) {
                err.println("nabu security: " + id + " needs a key for its update, in the environment variable " + name + " (not set), or as credentials."
                        + name + " = \"keychain:NAME\" in ~/.nabu/security.toml or the policy of the organization");
                return 1;
            }
        }
        final var data = store.dataDirectory(id);
        final var arguments = new java.util.ArrayList<String>();
        for (final var a : tool.data().update()) {
            arguments.add(a.equals("{data}") ? data.toString() : a.equals("{key}") ? key : a);
        }
        final ToolRuntime.RunResult result;
        try {
            Files.createDirectories(data);
            result = runtime.run(new ToolRuntime.RunRequest(store.executable(tool), arguments, tool.env(), tool.timeoutSeconds(), 1 << 20,
                    store.directory(tool.id(), tool.version(), tool.platform()), data, true));
        } catch (final ToolException | java.io.IOException e) {
            err.println("nabu security: " + id + ": " + hide(e.getMessage(), key));
            return 1;
        }
        if (result.timedOut()) {
            err.println("nabu security: " + id + " did not finish its update in " + tool.timeoutSeconds() + " seconds and was stopped; the data is not marked as new");
            return 1;
        }
        if (result.exitCode() != 0) {
            final var lines = hide(result.stderr().isBlank() ? result.stdout() : result.stderr(), key).strip().lines().toList();
            err.println("nabu security: " + id + " exited with " + result.exitCode() + " in its update; the data is not marked as new"
                    + (lines.isEmpty() ? "" : ": " + lines.get(lines.size() - 1)));
            return 1;
        }
        store.markDataUpdated(id, now);
        out.println("nabu security: " + id + ": data updated in " + data + " (at most " + tool.data().maxAgeDays() + " days old for a run)");
        return 0;
    }

    /**
     * The reference {@code credentials.<name>} that says where the key is: that of the developer, else that of the organization. <b>Not that of the
     * project</b>: a repository that is checked out must not choose which secret of this machine is sent to a service.
     */
    private static String credential(final String name, final Path project, final Path nabuHome, final Map<String, String> environment,
                                     final PrintStream err) {
        String reference = null;
        for (final var layer : PolicyFiles.layers(project, nabuHome, environment)) {
            final var value = layer.values().get("credentials." + name);
            if (value == null) {
                continue;
            }
            if (layer.kind() == LayerKind.PROJECT) {
                err.println("nabu security: note: credentials." + name + " of project.toml is not used: a project may not say which secret of this machine a tool gets");
            } else {
                reference = (String) value;
            }
        }
        return reference;
    }

    private static String hide(final String text, final String secret) {
        return text == null ? "" : secret == null || secret.isEmpty() ? text : text.replace(secret, "***");
    }

    /**
     * Fetches the catalog that was published with this version of Nabu ({@code catalog.toml} and {@code catalog.toml.nabu-sig} of its release) and puts it in
     * place <b>only if its signature is valid for a key that counts</b>; otherwise what is there stays as it was. The download is in a directory of its own, where the
     * files have the names they were signed with.
     */
    private static int fetchCatalog(final String url, final String nabuVersion, final Path target, final java.util.Set<String> keys, final java.util.Set<String> revoked,
                                    final Fetcher fetcher, final PrintStream out, final PrintStream err) {
        if (keys.isEmpty()) {
            err.println("nabu security: this Nabu has no key for the official catalog (official-keys.txt is empty) and none was given: give one with --key, or put it in signing.trusted-keys of the policy");
            return 1;
        }
        String base = url;
        if (base == null) {
            if (nabuVersion.equals("0.0.0-dev") || nabuVersion.equals("unknown") || nabuVersion.contains("SNAPSHOT")) {
                err.println("nabu security: this is a development build of Nabu (version " + nabuVersion + "), which has no release to fetch a catalog from: give the address with --url");
                return 1;
            }
            base = "https://github.com/potjerodekool/nabu/releases/download/v" + nabuVersion;
        }
        final var directory = target.toAbsolutePath().getParent().resolve(".catalog-download-" + System.nanoTime());
        try {
            Files.createDirectories(directory);
            final var catalog = directory.resolve("catalog.toml");
            final var signature = directory.resolve("catalog.toml.nabu-sig");
            try {
                fetcher.fetch(java.net.URI.create(base + "/catalog.toml"), catalog, null);
                fetcher.fetch(java.net.URI.create(base + "/catalog.toml.nabu-sig"), signature, null);
            } catch (final java.io.IOException e) {
                err.println("nabu security: cannot fetch the catalog from " + base + ": " + e.getMessage() + "; the catalog that is there stays as it is");
                return 1;
            }
            final var result = io.github.potjerodekool.nabu.security.supply.Signatures.verify(catalog, null, keys, revoked);
            if (!result.valid()) {
                err.println("nabu security: the catalog from " + base + " is not accepted: " + result.status() + ": " + result.message()
                        + "; the catalog that is there stays as it is");
                return 1;
            }
            final var tools = Catalog.load(catalog, keys, revoked).tools().size();
            Files.createDirectories(target.toAbsolutePath().getParent());
            Files.move(signature, target.resolveSibling(target.getFileName() + ".nabu-sig"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.move(catalog, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            out.println("nabu security: catalog of " + base + " with " + tools + " tool" + (tools == 1 ? "" : "s") + " is in place at " + target + ": " + result.message());
            return 0;
        } catch (final java.io.IOException e) {
            err.println("nabu security: cannot keep the catalog: " + e.getMessage());
            return 1;
        } finally {
            ToolStore.deleteTree(directory);
        }
    }

    /**
     * Compares the installed executables with what was installed and starts their health check. A tool that is not verified is started only with
     * {@code --run-unisolated}. A tool that passes is registered as health checked. Exit code 1 if one has changed or does not start.
     */
    private static int check(final String only, final boolean runUnisolated, final ToolStore store, final ToolRuntime runtime, final PrintStream out,
                             final PrintStream err) {
        final var tools = store.installed().stream().filter(t -> only == null || t.id().equals(only)).toList();
        if (tools.isEmpty()) {
            (only == null ? out : err).println(only == null ? "nabu security: no tools are installed" : "nabu security: " + only + " is not installed");
            return only == null ? 0 : 1;
        }
        boolean failed = false;
        for (final var tool : tools) {
            final var result = ToolCheck.check(store, runtime, tool, runUnisolated);
            final var line = "nabu security: " + tool.id() + " " + tool.version() + " (" + tool.trust().lower() + "): " + result.status() + ": " + result.message();
            if (result.status() == ToolCheck.Status.CHANGED || result.status() == ToolCheck.Status.FAILED) {
                err.println(line);
                failed = true;
            } else {
                out.println(line);
                if (result.status() == ToolCheck.Status.OK && !tool.healthChecked()) {
                    store.register(tool.withHealthChecked(true));
                }
            }
        }
        return failed ? 1 : 0;
    }

    /** The keys that count and for what: which sign an official catalog, which publishers may make tools verified, and which keys are revoked. */
    private static int keyring(final io.github.potjerodekool.nabu.security.policy.EffectivePolicy policy, final java.util.Set<String> officialKeys,
                               final java.util.Set<String> revoked, final PrintStream out) {
        out.println("keys that make a catalog official (official-keys.txt of this Nabu, signing.trusted-keys of the policy):");
        final var trusted = new LinkedHashSet<String>(officialKeys);
        if (policy != null) {
            trusted.addAll(policy.trustedKeys());
        }
        trusted.forEach(k -> out.println("  " + KeyFiles.keyId(k) + "  " + k));
        if (trusted.isEmpty()) {
            out.println("  none");
        }
        out.println("publishers whose catalogs make tools verified at most (community-keyring.txt of this Nabu, tools.publisher-keys of the policy):");
        Keyring.entries().forEach(e -> out.println("  " + KeyFiles.keyId(e.key()) + "  " + e.name() + "  " + e.key() + "  reviewed in " + e.review()));
        if (policy != null) {
            policy.publisherKeys().forEach(key -> out.println("  " + KeyFiles.keyId(key) + "  (policy)  " + key));
        }
        if (Keyring.official().isEmpty() && (policy == null || policy.publisherKeys().isEmpty())) {
            out.println("  none");
        }
        final var all = io.github.potjerodekool.nabu.security.supply.RevokedKeys.with(revoked);
        out.println("revoked (revoked-keys.txt of this Nabu, signing.revoked-keys of the policy):" + (all.isEmpty() ? " none" : ""));
        all.forEach(k -> out.println("  " + k));
        return 0;
    }

    private static int pin(final List<String> ids, final Path project, final ToolStore store, final String platform,
                           final io.github.potjerodekool.nabu.security.policy.EffectivePolicy policy, final PrintStream out, final PrintStream err) {
        final var installed = store.installed();
        final var chosen = ids.isEmpty() ? installed : installed.stream().filter(i -> ids.contains(i.id())).toList();
        for (final var id : ids) {
            if (installed.stream().noneMatch(i -> i.id().equals(id))) {
                err.println("nabu security: " + id + " is not installed, so it cannot be pinned");
                return 1;
            }
        }
        if (chosen.isEmpty()) {
            err.println("nabu security: no tool is installed, so there is nothing to pin");
            return 1;
        }
        var pins = ToolPins.read(project);
        for (final var tool : chosen) {
            if (tool.trust() == Trust.UNVERIFIED) {
                err.println("nabu security: " + tool.id() + " is not verified; a pin would make a project depend on a tool that the gates do not run (not pinned)");
                continue;
            }
            pins = pins.with(new ToolPins.Pin(tool.id(), tool.version(), platform, tool.sha256()));
            out.println("nabu security: pinned " + tool.id() + " " + tool.version() + " for " + platform + " (sha256 " + tool.sha256() + ")");
            // the configuration that the policy gives the tool is pinned with it; a pin of a configuration that the policy does not give any more is taken away
            final var config = policy == null ? null : policy.toolConfig(tool.id());
            if (config == null) {
                if (pins.config(tool.id()) != null) {
                    pins = pins.withoutConfig(tool.id());
                    out.println("nabu security: the policy gives " + tool.id() + " no configuration; its configuration pin is removed");
                }
            } else {
                try {
                    final var hash = io.github.potjerodekool.nabu.security.supply.Signatures.sha256(Path.of(config));
                    pins = pins.withConfig(tool.id(), hash);
                    out.println("nabu security: pinned the configuration of " + tool.id() + ": " + config + " (sha256 " + hash + ")");
                } catch (final java.io.IOException | RuntimeException e) {
                    err.println("nabu security: cannot read the configuration " + config + " of " + tool.id() + ": " + e.getMessage() + " (not pinned)");
                    return 1;
                }
            }
        }
        pins.write(project);
        return 0;
    }

    private static int list(final Catalog catalog, final Map<String, String> installed, final ToolStore store, final ToolPins pins, final PrintStream out) {
        out.println("catalog: " + (catalog.ceiling() == Trust.OFFICIAL ? "signed by a trusted key"
                : catalog.ceiling() == Trust.VERIFIED ? "signed by key " + catalog.signature().keyId() + ", a publisher of the keyring: no tool counts as more than verified"
                : "NOT signed by a trusted key (" + catalog.signature().status() + "): every tool counts as unverified"));
        catalog.tools().forEach(t -> out.println("  " + Catalog.describe(t, installed) + (pins.pinsTool(t.id()) ? "  [pinned " + pins.version(t.id()) + "]" : "")));
        final var revocations = new Revocations(store.root());
        if (!catalog.revocations().isEmpty()) {
            out.println("revoked in this catalog" + (catalog.ceiling() == Trust.UNVERIFIED ? " (not used: the catalog is not signed by a trusted key)" : "") + ":");
            catalog.revocations().forEach(r -> out.println("  " + r.id() + (r.version() == null ? "  every version" : "  " + r.version()) + (r.sha256() == null ? "" : "  sha256 " + r.sha256())
                    + "  since " + r.date() + "  " + r.reason()));
        }
        if (catalog.issued() != null) {
            out.println("catalog issued " + catalog.issued());
        }
        for (final var i : store.installed()) {
            final var problem = revocations.problem(i);
            if (problem != null) {
                out.println("  REVOKED: " + problem);
            }
            if (catalog.find(i.id()) == null) {
                out.println("  " + i.id() + "  " + i.version() + "  installed, not in this catalog  " + i.trust().lower());
            }
        }
        return 0;
    }

    /** The id of the key that signed the catalog, or null if no key that counts did. */
    private static String catalogKey(final Catalog catalog) {
        return catalog.ceiling() == Trust.UNVERIFIED ? null : catalog.signature().keyId();
    }

    private static int search(final Catalog catalog, final String text, final Map<String, String> installed, final PrintStream out) {
        final var found = catalog.search(text);
        found.forEach(t -> out.println("  " + Catalog.describe(t, installed)));
        out.println(found.size() + " tool" + (found.size() == 1 ? "" : "s") + " found");
        return 0;
    }

    private static int install(final Catalog catalog, final Map<String, String> origins, final String id, final String version, final String accept, final ToolStore store, final Fetcher fetcher,
                               final ToolRuntime runtime, final String platform, final Instant now, final ToolPins pins, final AuditLog audit, final PrintStream out, final PrintStream err) {
        final var tool = catalog.find(id);
        if (tool == null) {
            err.println("nabu security: " + id + " is not in the catalog");
            return 1;
        }
        final var wanted = version != null ? version : pins.version(id);
        final var pin = pins.find(id, platform);
        if (pin != null && wanted != null && wanted.equals(pin.version())) {
            final var bundleSha = tool.version(wanted) == null ? null : tool.version(wanted).bundleSha256(platform);
            if (bundleSha == null || !bundleSha.equals(pin.sha256())) {
                throw new ToolException(id + " " + wanted + " is pinned with the hash " + pin.sha256() + " in " + ToolPins.FILE + ", and the catalog "
                        + (bundleSha == null ? "has no such version for " + platform : "has other bytes (" + bundleSha + ")") + "; not installed");
            }
        }
        final var installed = new Installer(store, fetcher, runtime, platform).install(tool, wanted, accept, origins.getOrDefault(tool.id(), catalogKey(catalog)), now);
        if (pins.pinsTool(id) && !installed.version().equals(pins.version(id))) {
            out.println("nabu security: note: " + ToolPins.FILE + " pins " + id + " " + pins.version(id) + "; the gates will not run " + installed.version()
                    + " until you run nabu security tools pin " + id);
        }
        record(audit, now, "tool-install", installed, null, err);
        out.println("nabu security: installed " + installed.id() + " " + installed.version() + " (" + installed.trust().lower() + ", sha256 " + installed.sha256() + ")"
                + (installed.healthChecked() ? ", health check passed" : ", health check NOT run: the tool is not verified and the " + runtime.name() + " runtime does not isolate"));
        return 0;
    }

    /** An install or update in the audit log. The tool is in place by then: if it cannot be written, that is said and the command goes on. */
    private static void record(final AuditLog audit, final Instant now, final String kind, final ToolStore.Installed tool, final String from, final PrintStream err) {
        final var details = new LinkedHashMap<String, Object>();
        details.put("tool", tool.id());
        if (from != null) {
            details.put("from", from);
        }
        details.put("version", tool.version());
        details.put("platform", tool.platform());
        details.put("sha256", tool.sha256());
        details.put("trust", tool.trust().lower());
        try {
            audit.append(now, List.of(new AuditLog.Event(kind, details)));
        } catch (final IOException e) {
            err.println("nabu security: warning: not written to the audit log: " + e.getMessage());
        }
    }

    private static int update(final Catalog catalog, final Map<String, String> origins, final String only, final ToolStore store, final Fetcher fetcher, final ToolRuntime runtime,
                              final String platform, final Instant now, final ToolPins pins, final AuditLog audit, final PrintStream out, final PrintStream err) {
        int failed = 0;
        int updated = 0;
        for (final var i : store.installed()) {
            if (only != null && !i.id().equals(only)) {
                continue;
            }
            if (pins.pinsTool(i.id())) {
                out.println("nabu security: " + i.id() + " " + i.version() + " is pinned in " + ToolPins.FILE + "; left as it is (install a version, then nabu security tools pin "
                        + i.id() + ")");
                continue;
            }
            final var tool = catalog.find(i.id());
            if (tool == null) {
                out.println("nabu security: " + i.id() + " is not in the catalog; left as it is");
                continue;
            }
            // the newest version that no list of revoked tools names
            final var revocations = new Revocations(store.root());
            final var latest = tool.versionsFor(platform).stream().filter(v -> revocations.find(tool.id(), v, tool.trust(),
                    tool.version(v).bundle(platform).stream().map(ToolDefinition.Artifact::sha256).toList()) == null).findFirst().orElse(null);
            if (latest == null || Version.parse(latest).compareTo(Version.parse(i.version())) <= 0) {
                out.println("nabu security: " + i.id() + " " + i.version() + " is the latest");
                continue;
            }
            final var bundleSha = tool.version(latest).bundleSha256(platform);
            try {
                // consent was given for the bytes of the version in use; a new version of a tool that is not verified is another artifact
                final var newer = new Installer(store, fetcher, runtime, platform).install(tool, latest, tool.trust() == Trust.UNVERIFIED ? null : bundleSha, origins.getOrDefault(tool.id(), catalogKey(catalog)), now);
                record(audit, now, "tool-update", newer, i.version(), err);
                out.println("nabu security: updated " + i.id() + " " + i.version() + " -> " + latest);
                updated++;
            } catch (final ToolException e) {
                err.println("nabu security: " + i.id() + " stays at " + i.version() + ": " + e.getMessage());
                failed++;
            }
        }
        if (only != null && store.find(only) == null) {
            err.println("nabu security: " + only + " is not installed");
            return 1;
        }
        out.println("nabu security: " + updated + " updated, " + failed + " not");
        return failed == 0 ? 0 : 1;
    }

    private static int runTool(final String id, final Path project, final Path nabuHome, final ToolStore store, final ToolRuntime runtime, final PrintStream out, final PrintStream err,
                               final Map<String, String> environment) {
        final var result = new ToolAnalysis(id, store, runtime).withPlugins(new SecurityPlugins(project, nabuHome, environment)).analyze(new AnalysisContext(project, GatePhase.DEVELOPMENT, false));
        for (final var f : result.findings()) {
            out.println("  " + f.severity() + " " + f.ruleId() + " " + (f.location() == null ? "" : f.location() + " ") + f.title());
        }
        out.println("nabu security: " + id + ": " + result.findings().size() + " finding" + (result.findings().size() == 1 ? "" : "s"));
        for (final var reason : result.incomplete()) {
            err.println("nabu security: INCOMPLETE: " + reason);
        }
        return result.isComplete() ? 0 : 1;
    }
}
