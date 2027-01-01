package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.GatePhase;
import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.sbom.SbomException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code nabu security gate build|release [--project <dir>] [--module <name>] [--data <dir>]} runs a gate on its own,
 * {@code nabu security gate build [--lock <file>...] [--sbom <file>...] [--project <dir>] [--data <dir>]} the build gate over lock files of another
 * build tool and stored SBOMs,
 * {@code nabu security gate deployment [--artifacts <dir>] [--manifests <dir>]} the deployment gate over the files and Kubernetes manifests that are rolled out, and {@code nabu
 * security status [--project <dir>]} shows the result of the last one (the one {@code nabu build} ran, or this command).
 *
 * <p>Exit code: 0 if the gate does not block (PASS, WARN, or a gate that is not mandatory), 1 if it blocks or cannot be run, 2 for the
 * command line. Without a security policy in the project there is nothing to judge: that is said, and the exit code is 0.
 */
public final class GateCommand {

    private GateCommand() {
    }

    public static int run(final String command, final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                          final Map<String, String> environment, final Instant now, final String toolVersion) {
        try {
            return command.equals("gate") ? gate(args, out, err, nabuHome, environment, now, toolVersion) : status(args, out, err);
        } catch (final IllegalStateException | PolicyException | SbomException | IOException e) {
            err.println("nabu security: " + e.getMessage());
            return 1;
        }
    }

    private static int gate(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                            final Map<String, String> environment, final Instant now, final String toolVersion) {
        if (args.isEmpty() || !List.of("build", "release", "deployment").contains(args.get(0))) {
            err.println("nabu security gate: build, release or deployment (development has no checks yet)");
            return 2;
        }
        final var phase = GatePhase.valueOf(args.get(0).toUpperCase(java.util.Locale.ROOT));
        Path artifacts = null;
        Path manifests = null;
        Path project = Path.of("").toAbsolutePath();
        Path data = null;
        final var modules = new ArrayList<String>();
        final var locks = new ArrayList<Path>();
        final var sboms = new ArrayList<Path>();
        for (int i = 1; i < args.size(); i++) {
            final var arg = args.get(i);
            if (arg.equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--data") && i + 1 < args.size()) {
                data = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--artifacts") && i + 1 < args.size()) {
                artifacts = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--manifests") && i + 1 < args.size()) {
                manifests = Path.of(args.get(++i)).toAbsolutePath();
            } else if (arg.equals("--lock") && i + 1 < args.size()) {
                locks.add(Path.of(args.get(++i)).toAbsolutePath());
            } else if (arg.equals("--sbom") && i + 1 < args.size()) {
                sboms.add(Path.of(args.get(++i)).toAbsolutePath());
            } else if (arg.equals("--module") && i + 1 < args.size()) {
                modules.add(args.get(++i));
            } else {
                err.println("nabu security gate: unknown option " + arg);
                return 2;
            }
        }
        if (phase == GatePhase.DEPLOYMENT || artifacts != null || manifests != null) {
            if (phase != GatePhase.DEPLOYMENT || artifacts == null && manifests == null || !modules.isEmpty() || !locks.isEmpty() || !sboms.isEmpty()) {
                err.println("nabu security gate: deployment --artifacts <dir> and/or --manifests <dir>, without --module, --lock and --sbom");
                return 2;
            }
            final var result = DeploymentGate.run(project, artifacts, manifests, nabuHome, environment, data, toolVersion, now);
            print(out, phase, result.judgement().gate().outcome().name(), result.judgement().gate().reasons(), result.judgement().blocks());
            return result.blocks() ? 1 : 0;
        }
        if (!locks.isEmpty() || !sboms.isEmpty()) {
            if (phase != GatePhase.BUILD || !modules.isEmpty()) {
                err.println("nabu security gate: --lock and --sbom are for the build gate, without --module");
                return 2;
            }
            final var result = BuildGate.runForStored(project, locks, sboms, nabuHome, environment, data, toolVersion, now);
            print(out, phase, result.judgement().gate().outcome().name(), result.judgement().gate().reasons(), result.judgement().blocks());
            return result.blocks() ? 1 : 0;
        }
        if (!java.nio.file.Files.exists(project.resolve("project.toml"))) {
            err.println("nabu security: " + project.resolve("project.toml") + " does not exist (give the directory of the project with --project)");
            return 1;
        }
        final var result = BuildGate.run(project, modules.isEmpty() ? null : modules, phase, nabuHome, environment, data, toolVersion, now);
        if (!result.active()) {
            out.println("nabu security: this project has no security policy ([security] in project.toml, the organization file or "
                    + "~/.nabu/security.toml): nothing was checked");
            return 0;
        }
        print(out, result.judgement().gate().phase(), result.judgement().gate().outcome().name(), result.judgement().gate().reasons(),
                result.judgement().blocks());
        return result.blocks() ? 1 : 0;
    }

    static void print(final PrintStream out, final GatePhase phase, final String outcome, final List<String> reasons, final boolean blocks) {
        out.println("nabu security: " + phase.name().toLowerCase(java.util.Locale.ROOT) + " gate: " + outcome + (blocks ? " (blocks)" : ""));
        for (final var reason : reasons) {
            out.println("  " + reason);
        }
    }

    @SuppressWarnings("unchecked")
    private static int status(final List<String> args, final PrintStream out, final PrintStream err) throws IOException {
        Path project = Path.of("").toAbsolutePath();
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--project") && i + 1 < args.size()) {
                project = Path.of(args.get(++i)).toAbsolutePath();
            } else {
                err.println("nabu security status: unknown option " + args.get(i));
                return 2;
            }
        }
        final var text = BuildGate.lastResult(project);
        if (text == null) {
            out.println("nabu security: no gate has run for this project yet (" + BuildGate.LAST_RESULT + " does not exist)");
            return 0;
        }
        final var report = JsonReader.object(JsonReader.parse(text));
        out.println("nabu security: last result " + report.get("generatedAt") + ": " + report.get("outcome"));
        for (final var gate : JsonReader.array(report.get("gates"))) {
            final var g = JsonReader.object(gate);
            out.println("  " + g.get("phase") + " gate: " + g.get("outcome"));
            for (final var reason : JsonReader.array(g.get("reasons"))) {
                out.println("    " + reason);
            }
        }
        final var data = (Map<String, Object>) report.get("data");
        if (data != null) {
            data.forEach((k, v) -> out.println("  " + k + ": " + v));
        }
        out.println("  findings: " + JsonReader.array(report.get("findings")).size());
        return 0;
    }
}
