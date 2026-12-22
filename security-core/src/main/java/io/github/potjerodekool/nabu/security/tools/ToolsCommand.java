package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.AnalysisContext;
import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.osv.Version;
import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.SupplyException;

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
 * </pre>
 *
 * Exit code: 0, 1 (it could not be done; the reason is printed), 2 (the command line).
 */
public final class ToolsCommand {

    private ToolsCommand() {
    }

    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome, final Map<String, String> environment,
                          final Fetcher fetcher, final ToolRuntime runtime, final String platform, final Instant now) {
        final var sub = args.isEmpty() ? "list" : args.get(0);
        if (!List.of("list", "search", "install", "uninstall", "update", "run").contains(sub)) {
            err.println("nabu security tools: unknown command " + sub + " (list, search, install, uninstall, update, run)");
            return 2;
        }
        Path catalogFile = nabuHome.resolve("security").resolve("catalog.toml");
        Path project = Path.of("").toAbsolutePath();
        final var keys = new LinkedHashSet<String>();
        final var positional = new java.util.ArrayList<String>();
        String version = null;
        String accept = null;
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
            } else if (arg.equals("--accept-unverified") && more) {
                accept = args.get(++i);
            } else if (!arg.startsWith("-")) {
                positional.add(arg);
            } else {
                err.println("nabu security tools " + sub + ": unknown option " + arg);
                return 2;
            }
        }
        final boolean needsId = !sub.equals("list") && !sub.equals("update");
        if (needsId && positional.size() != 1) {
            err.println("nabu security tools " + sub + ": " + (sub.equals("search") ? "a text to search for" : "one tool id") + " is required");
            return 2;
        }
        if (positional.size() > 1 || (sub.equals("list") && !positional.isEmpty())) {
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
            if (sub.equals("run")) {
                return runTool(positional.get(0), project, store, runtime, out, err, environment);
            }
            if (keys.isEmpty() && Files.exists(project.resolve("project.toml"))) {
                keys.addAll(PolicyFiles.load(project, nabuHome, environment).trustedKeys());
            }
            if (!Files.isRegularFile(catalogFile)) {
                err.println("nabu security: there is no catalog at " + catalogFile + " (give one with --catalog)");
                return 1;
            }
            final var catalog = Catalog.load(catalogFile, keys);
            final var installed = new LinkedHashMap<String, String>();
            store.installed().forEach(i -> installed.put(i.id(), i.version()));
            return switch (sub) {
                case "list" -> list(catalog, installed, store, out);
                case "search" -> search(catalog, positional.get(0), installed, out);
                case "install" -> install(catalog, positional.get(0), version, accept, store, fetcher, runtime, platform, now, out, err);
                default -> update(catalog, positional.isEmpty() ? null : positional.get(0), store, fetcher, runtime, platform, now, out, err);
            };
        } catch (final ToolException | PolicyException | SupplyException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        }
    }

    private static int list(final Catalog catalog, final Map<String, String> installed, final ToolStore store, final PrintStream out) {
        out.println("catalog: " + (catalog.signed() ? "signed by a trusted key" : "NOT signed by a trusted key (" + catalog.signature().status() + "): every tool counts as unverified"));
        catalog.tools().forEach(t -> out.println("  " + Catalog.describe(t, installed)));
        for (final var i : store.installed()) {
            if (catalog.find(i.id()) == null) {
                out.println("  " + i.id() + "  " + i.version() + "  installed, not in this catalog  " + i.trust().lower());
            }
        }
        return 0;
    }

    private static int search(final Catalog catalog, final String text, final Map<String, String> installed, final PrintStream out) {
        final var found = catalog.search(text);
        found.forEach(t -> out.println("  " + Catalog.describe(t, installed)));
        out.println(found.size() + " tool" + (found.size() == 1 ? "" : "s") + " found");
        return 0;
    }

    private static int install(final Catalog catalog, final String id, final String version, final String accept, final ToolStore store, final Fetcher fetcher,
                               final ToolRuntime runtime, final String platform, final Instant now, final PrintStream out, final PrintStream err) {
        final var tool = catalog.find(id);
        if (tool == null) {
            err.println("nabu security: " + id + " is not in the catalog");
            return 1;
        }
        final var installed = new Installer(store, fetcher, runtime, platform).install(tool, version, accept, now);
        out.println("nabu security: installed " + installed.id() + " " + installed.version() + " (" + installed.trust().lower() + ", sha256 " + installed.sha256() + ")"
                + (installed.healthChecked() ? ", health check passed" : ", health check NOT run: the tool is not verified and the " + runtime.name() + " runtime does not isolate"));
        return 0;
    }

    private static int update(final Catalog catalog, final String only, final ToolStore store, final Fetcher fetcher, final ToolRuntime runtime,
                              final String platform, final Instant now, final PrintStream out, final PrintStream err) {
        int failed = 0;
        int updated = 0;
        for (final var i : store.installed()) {
            if (only != null && !i.id().equals(only)) {
                continue;
            }
            final var tool = catalog.find(i.id());
            if (tool == null) {
                out.println("nabu security: " + i.id() + " is not in the catalog; left as it is");
                continue;
            }
            final var latest = tool.versionsFor(platform).stream().findFirst().orElse(null);
            if (latest == null || Version.parse(latest).compareTo(Version.parse(i.version())) <= 0) {
                out.println("nabu security: " + i.id() + " " + i.version() + " is the latest");
                continue;
            }
            final var artifact = tool.version(latest).forPlatform(platform);
            try {
                // consent was given for the bytes of the version in use; a new version of a tool that is not verified is another artifact
                new Installer(store, fetcher, runtime, platform).install(tool, latest, tool.trust() == Trust.UNVERIFIED ? null : artifact.sha256(), now);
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

    private static int runTool(final String id, final Path project, final ToolStore store, final ToolRuntime runtime, final PrintStream out, final PrintStream err,
                               final Map<String, String> environment) {
        final var result = new ToolAnalysis(id, store, runtime).analyze(new AnalysisContext(project, GatePhase.DEVELOPMENT, false));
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
