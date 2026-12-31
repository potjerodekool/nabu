package io.github.potjerodekool.nabu.security.remediation;

import io.github.potjerodekool.nabu.security.osv.Database;
import io.github.potjerodekool.nabu.security.osv.Matcher;
import io.github.potjerodekool.nabu.security.osv.Version;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedArtifact;
import io.github.potjerodekool.nabu.security.sbom.LockedModule;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.Project;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Plans the lowest versions that are not affected by the advisories of the local data, for the artifacts of {@code nabu.lock}. A version is only
 * changed where the project itself names it: in {@code [dependencies]} of a module, or in a {@code [dependency-management]} table. What comes
 * with another dependency, from a BOM, as a range or for a processor is said and left to a person.
 */
public final class FixPlanner {

    private final Database database;
    private final Path projectFile;
    private final List<String> manual = new ArrayList<>();
    private final LinkedHashMap<String, FixPlan.Change> changes = new LinkedHashMap<>();

    private FixPlanner(final Database database, final Path projectFile) {
        this.database = database;
        this.projectFile = projectFile;
    }

    /** @param modules the modules to plan for, or null for all */
    public static FixPlan plan(final Path projectDirectory, final List<String> modules, final Database database) {
        final var projectFile = projectDirectory.resolve("project.toml");
        final Project project = Parser.parseProject(projectFile);
        final var lockFile = projectDirectory.resolve("nabu.lock");
        if (!Files.exists(lockFile)) {
            throw new SbomException(lockFile + " does not exist: run nabu build first");
        }
        final var planner = new FixPlanner(database, projectFile);
        final var locked = LockReader.read(lockFile);
        final var names = project.modules().stream().map(Module::name).toList();
        if (modules != null) {
            modules.stream().filter(m -> !names.contains(m)).findFirst().ifPresent(m -> {
                throw new SbomException("there is no module " + m + " in " + projectFile);
            });
        }
        for (final var module : project.modules()) {
            if (modules == null || modules.contains(module.name())) {
                for (final var group : locked) {
                    if (group.name().equals(module.name())) {
                        planner.module(module, group);
                    } else if (group.name().startsWith(module.name() + ":")) {
                        planner.other(group);
                    }
                }
            }
        }
        return new FixPlan(List.copyOf(planner.changes.values()), planner.manual.stream().distinct().toList());
    }

    /** The annotation processors, the code generator, the test runner and the plugins of a module: said, not changed. */
    private void other(final LockedModule group) {
        for (final var artifact : group.artifacts()) {
            final var vulnerable = advisories(name(artifact), artifact.version());
            if (!vulnerable.isEmpty()) {
                manual.add(group.name() + ": " + name(artifact) + " " + artifact.version() + " (" + String.join(", ", vulnerable)
                        + ") is used by the build itself; change it by hand");
            }
        }
    }

    private void module(final Module module, final LockedModule locked) {
        for (final var artifact : locked.artifacts()) {
            final var name = name(artifact);
            final var advisories = advisories(name, artifact.version());
            if (advisories.isEmpty()) {
                continue;
            }
            final var what = module.name() + ": " + name + " " + artifact.version() + " (" + String.join(", ", advisories) + ")";
            final var target = target(name, artifact.version());
            if (target == null) {
                manual.add(what + ": no version that is not affected is known");
                continue;
            }
            final var needed = what + ": needs " + target + " or later; ";
            final var declared = module.dependencies().stream()
                    .filter(d -> d.groupId().equals(artifact.groupId()) && d.artifactId().equals(artifact.artifactId())).findFirst().orElse(null);
            if (declared == null) {
                manual.add(needed + "it is not a dependency of the module itself, " + through(module, locked, artifact));
                continue;
            }
            final var moduleFile = module.directory().resolve("module.toml");
            if (declared.version() != null) {
                if (!declared.version().equals(artifact.version())) {
                    manual.add(needed + "module.toml asks for " + declared.version() + " and the lock has " + artifact.version()
                            + " (a range, a managed version or an old lock: run nabu build, or change it by hand)");
                    continue;
                }
                final var key = name + (declared.classifier() == null ? "" : ":" + declared.classifier());
                if (!change(moduleFile, "dependencies", key, name, artifact.version(), target, advisories)) {
                    manual.add(needed + "its entry in " + moduleFile + " is not one line with that version");
                }
            } else if (!change(moduleFile, "dependency-management", name, name, artifact.version(), target, advisories)
                    && !change(projectFile, "dependency-management", name, name, artifact.version(), target, advisories)) {
                manual.add(needed + "its version comes from an imported BOM: import a newer one, or manage the version in [dependency-management]");
            }
        }
    }

    /** "it comes with g:a": the dependencies of the module that lead to this artifact, as far as the lock records who asks for what. */
    private static String through(final Module module, final LockedModule locked, final LockedArtifact artifact) {
        final var byPurl = new LinkedHashMap<String, LockedArtifact>();
        locked.artifacts().forEach(a -> byPurl.put(a.purl(), a));
        final var direct = new LinkedHashSet<String>();
        final var seen = new java.util.HashSet<String>();
        final var todo = new java.util.ArrayDeque<LockedArtifact>(List.of(artifact));
        while (!todo.isEmpty()) {
            final var next = todo.removeFirst();
            if (!seen.add(next.purl())) {
                continue;
            }
            if (next != artifact && next.by().contains("module")) {
                direct.add(name(next));
                continue;
            }
            next.by().stream().map(byPurl::get).filter(java.util.Objects::nonNull).forEach(todo::add);
        }
        return direct.isEmpty() ? "and the lock does not say what brings it in (nabu deps " + module.name() + ")" : "it comes with " + String.join(", ", direct);
    }

    private Set<String> advisories(final String name, final String version) {
        final var result = new LinkedHashSet<String>();
        for (final var advisory : database.forPackage(name)) {
            if (Matcher.match(advisory, name, version) != null) {
                result.add(advisory.id());
            }
        }
        return result;
    }

    /** The lowest version named as fixed that no advisory affects, or null: the fix of one advisory can be a version that another affects. */
    private String target(final String name, final String version) {
        var candidate = version;
        final var tried = new java.util.HashSet<String>();
        while (tried.add(candidate)) {
            String higher = null;
            boolean affected = false;
            for (final var advisory : database.forPackage(name)) {
                final var match = Matcher.match(advisory, name, candidate);
                if (match == null) {
                    continue;
                }
                affected = true;
                final var lowest = match.fixedIn().stream().min(java.util.Comparator.comparing(Version::parse)).orElse(null);
                if (lowest == null) {
                    return null;
                }
                if (higher == null || Version.parse(lowest).compareTo(Version.parse(higher)) > 0) {
                    higher = lowest;
                }
            }
            if (!affected) {
                return candidate;
            }
            candidate = higher;
        }
        return null;
    }

    static FixPlan.Level level(final String from, final String to) {
        final var a = from.split("[.-]");
        final var b = to.split("[.-]");
        if (!part(a, 0).equals(part(b, 0))) {
            return FixPlan.Level.MAJOR;
        }
        return part(a, 1).equals(part(b, 1)) ? FixPlan.Level.PATCH : FixPlan.Level.MINOR;
    }

    private static String part(final String[] parts, final int index) {
        return index < parts.length ? parts[index] : "0";
    }

    /** Plans a new version for the line of {@code key} in the table; false if there is no such line with the old version. */
    private boolean change(final Path file, final String table, final String key, final String artifact, final String from, final String to,
                           final Set<String> advisories) {
        final List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        }
        final var header = Pattern.compile("\\s*\\[\\s*" + Pattern.quote(table) + "\\s*]\\s*(#.*)?");
        final var entry = Pattern.compile("\\s*([\"'])" + Pattern.quote(key) + "\\1\\s*=.*");
        final var version = Pattern.compile("(\\bversion\\s*=\\s*[\"'])([^\"']*)([\"'])");
        boolean inTable = false;
        for (int i = 0; i < lines.size(); i++) {
            final var line = lines.get(i);
            if (line.strip().startsWith("[")) {
                inTable = header.matcher(line).matches();
            } else if (inTable && entry.matcher(line).matches()) {
                final var found = version.matcher(line);
                if (!found.find()) {
                    return false;
                }
                final var id = file + ":" + (i + 1);
                final var earlier = changes.get(id);
                // a managed version that several modules use: one change, to the highest that one of them needs
                final var old = earlier == null ? found.group(2) : earlier.from();
                if (earlier == null && !old.equals(from)) {
                    return false;
                }
                final var target = earlier != null && Version.parse(earlier.to()).compareTo(Version.parse(to)) > 0 ? earlier.to() : to;
                final var all = new LinkedHashSet<String>(advisories);
                if (earlier != null) {
                    all.addAll(earlier.advisories());
                }
                changes.put(id, new FixPlan.Change(file, i + 1, line, line.substring(0, found.start(2)) + target + line.substring(found.end(2)),
                        artifact, old, target, level(old, target), List.copyOf(all)));
                return true;
            }
        }
        return false;
    }

    private static String name(final LockedArtifact artifact) {
        return artifact.groupId() + ":" + artifact.artifactId();
    }
}
