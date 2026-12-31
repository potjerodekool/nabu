package io.github.potjerodekool.nabu.security.remediation;

import io.github.potjerodekool.nabu.security.gate.FixBaseline;
import io.github.potjerodekool.nabu.security.osv.Database;
import io.github.potjerodekool.nabu.security.osv.OsvStore;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityCommand;
import io.github.potjerodekool.nabu.security.osv.VulnerabilityScan;
import io.github.potjerodekool.nabu.security.policy.PolicyException;
import io.github.potjerodekool.nabu.security.policy.PolicyFiles;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.nabu.security.sbom.SbomGenerator;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code nabu security fix [--plan | --apply [--major | --auto]] [--project <dir>] [--module <name>] [--data <dir>]}: the plan of
 * {@link FixPlanner} as a diff, or written into the files. It only writes: {@code nabu} itself builds and tests after it ({@code security fix
 * --apply} of the command line), and with {@code --restore} puts back what was there.
 *
 * <p>Exit code: 0 (with {@code --apply}: something was changed), {@link #NOTHING_TO_APPLY}, 1 if it cannot be done, 2 for the command line.
 */
public final class FixCommand {

    public static final int NOTHING_TO_APPLY = 3;

    /** Where {@code --apply} keeps what it is going to change, for {@code --restore}. */
    static final String BACKUP = "target/nabu/security/fix-backup";

    private static final String USAGE = "nabu security fix [--plan | --apply [--major | --auto]] [--project <dir>] [--module <name>] [--data <dir>]";

    private FixCommand() {
    }

    public static int run(final List<String> args, final PrintStream out, final PrintStream err, final Path nabuHome,
                          final Map<String, String> environment) {
        Path project = Path.of("").toAbsolutePath();
        Path data = null;
        final var modules = new ArrayList<String>();
        boolean apply = false;
        boolean plan = false;
        boolean major = false;
        boolean auto = false;
        boolean restore = false;
        boolean done = false;
        for (int i = 0; i < args.size(); i++) {
            final var arg = args.get(i);
            switch (arg) {
                case "--plan" -> plan = true;
                case "--apply" -> apply = true;
                case "--major" -> major = true;
                case "--auto" -> auto = true;
                case "--restore" -> restore = true;
                case "--done" -> done = true;
                case "--project", "--module", "--data" -> {
                    if (i + 1 == args.size()) {
                        err.println(USAGE);
                        return 2;
                    }
                    final var value = args.get(++i);
                    if (arg.equals("--module")) {
                        modules.add(value);
                    } else if (arg.equals("--project")) {
                        project = Path.of(value).toAbsolutePath();
                    } else {
                        data = Path.of(value).toAbsolutePath();
                    }
                }
                default -> {
                    err.println("nabu security fix: unknown option " + arg);
                    err.println(USAGE);
                    return 2;
                }
            }
        }
        if (apply && plan || (major || auto) && !apply || major && auto) {
            err.println(USAGE);
            return 2;
        }
        try {
            if (done) {
                // the build after --apply is over
                FixBaseline.clear(project);
                return 0;
            }
            if (restore) {
                FixBaseline.clear(project);
                return restore(project, out, err);
            }
            final var store = new OsvStore(VulnerabilityCommand.dataDirectory(nabuHome, environment, data));
            if (store.state().isEmpty()) {
                err.println("nabu security fix: there is no vulnerability data: run nabu security update");
                return 1;
            }
            final var database = store.load();
            final var planned = FixPlanner.plan(project, modules.isEmpty() ? null : modules, database);
            print(project, planned, out);
            if (!apply) {
                return 0;
            }
            var selected = planned.changes();
            if (auto) {
                final var allowed = PolicyFiles.load(project, nabuHome, environment).remediationAuto();
                if (!allowed.equals("patch")) {
                    out.println("nabu security fix: nothing applied: remediation.auto is \"none\", so a person decides (nabu security fix --apply)");
                    return NOTHING_TO_APPLY;
                }
                selected = selected.stream().filter(c -> c.level() == FixPlan.Level.PATCH).toList();
            } else if (!major) {
                selected = selected.stream().filter(c -> c.level() != FixPlan.Level.MAJOR).toList();
            }
            if (selected.size() < planned.changes().size()) {
                out.println("nabu security fix: " + (planned.changes().size() - selected.size()) + " change(s) left out: "
                        + (auto ? "--auto applies patch versions only" : "a major version needs --major"));
            }
            if (selected.isEmpty()) {
                out.println("nabu security fix: nothing to apply");
                return NOTHING_TO_APPLY;
            }
            // taken before the files change: what is in the artifacts that stay as they are
            final var left = left(project, database, selected);
            apply(project, selected);
            FixBaseline.set(project, left);
            if (!left.isEmpty()) {
                out.println("nabu security fix: " + left.size() + " vulnerability finding(s) stay; they do not block the build that follows, an ordinary build still does");
            }
            out.println("nabu security fix: " + selected.size() + " change(s) written, not committed");
            return 0;
        } catch (final PolicyException | SbomException | IllegalStateException | io.github.potjerodekool.tools.ProjectException | IOException e) {
            err.println("nabu security fix: " + e.getMessage());
            return 1;
        }
    }

    /** The fingerprints of the findings in the artifacts that are not changed, as the build gate would report them. */
    private static Set<String> left(final Path project, final Database database, final List<FixPlan.Change> changes) {
        final var changed = changes.stream().map(FixPlan.Change::artifact).collect(Collectors.toSet());
        final var result = new HashSet<String>();
        final var now = Instant.now();
        for (final var module : SbomGenerator.moduleNames(project)) {
            final var bom = SbomGenerator.generate(project, module, new SbomGenerator.Options("fix", now, false, ""));
            for (final var finding : VulnerabilityScan.scan(bom, database, Integer.MAX_VALUE, now).result().findings()) {
                if (changed.stream().noneMatch(artifact -> finding.componentId().startsWith("pkg:maven/" + artifact.replace(':', '/') + "@"))) {
                    result.add(finding.fingerprint());
                }
            }
        }
        return result;
    }

    private static void print(final Path project, final FixPlan plan, final PrintStream out) {
        if (plan.changes().isEmpty() && plan.manual().isEmpty()) {
            out.println("nabu security fix: no dependency in nabu.lock is affected by an advisory of the data");
            return;
        }
        for (final var change : plan.changes()) {
            final var file = change.file().startsWith(project) ? project.relativize(change.file()).toString().replace('\\', '/') : change.file().toString();
            out.println(file + ":" + change.line() + "  " + change.artifact() + " " + change.from() + " -> " + change.to() + " ("
                    + change.level().name().toLowerCase(java.util.Locale.ROOT) + "; " + String.join(", ", change.advisories()) + ")");
            out.println("- " + change.before());
            out.println("+ " + change.after());
        }
        if (!plan.manual().isEmpty()) {
            out.println("by hand:");
            plan.manual().forEach(m -> out.println("  " + m));
        }
    }

    /** Writes the changes, keeping the files and nabu.lock (which the next build writes anew) as they were. */
    private static void apply(final Path project, final List<FixPlan.Change> changes) throws IOException {
        final var byFile = new LinkedHashMap<Path, List<FixPlan.Change>>();
        changes.forEach(c -> byFile.computeIfAbsent(c.file(), f -> new ArrayList<>()).add(c));
        final var backup = project.resolve(BACKUP);
        Files.createDirectories(backup);
        final var kept = new ArrayList<Path>(byFile.keySet());
        kept.add(project.resolve("nabu.lock"));
        final var list = new StringBuilder();
        for (int i = 0; i < kept.size(); i++) {
            Files.copy(kept.get(i), backup.resolve(Integer.toString(i)), StandardCopyOption.REPLACE_EXISTING);
            list.append(kept.get(i)).append('\n');
        }
        Files.writeString(backup.resolve("files"), list);
        for (final var entry : byFile.entrySet()) {
            var text = Files.readString(entry.getKey(), StandardCharsets.UTF_8);
            for (final var change : entry.getValue()) {
                // the whole line, so that the line endings and everything around it stay as they are
                text = text.replace(change.before(), change.after());
            }
            Files.writeString(entry.getKey(), text, StandardCharsets.UTF_8);
        }
    }

    private static int restore(final Path project, final PrintStream out, final PrintStream err) throws IOException {
        final var backup = project.resolve(BACKUP);
        final var list = backup.resolve("files");
        if (!Files.exists(list)) {
            err.println("nabu security fix: there is nothing to restore");
            return 1;
        }
        final var files = Files.readAllLines(list, StandardCharsets.UTF_8);
        for (int i = 0; i < files.size(); i++) {
            Files.copy(backup.resolve(Integer.toString(i)), Path.of(files.get(i)), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.delete(list);
        out.println("nabu security fix: put back what was there before --apply");
        return 0;
    }
}
