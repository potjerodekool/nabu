package io.github.potjerodekool.nabu.build.resolve;

import io.github.potjerodekool.tools.model.Repository;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The effective model of a pom, as far as dependencies go: the parent chain applied (properties, dependencyManagement and
 * dependencies are inherited), {@code ${...}} filled in, BOMs ({@code <scope>import</scope>}) merged into the dependencyManagement,
 * and the management applied to the dependencies that leave out a version, scope or exclusions.
 *
 * <p>Not supported, and said so in {@link Effective#warnings()}: profiles (their dependencies are not used).
 */
final class PomModels {

    /** A dependency of an effective pom; the version may be a range, it is null only for a dependency that is managed elsewhere. */
    record Dep(String groupId, String artifactId, String version, String scope, String type, String classifier,
               boolean optional, List<Exclusion> exclusions) {

        String key() {
            return groupId + ":" + artifactId + ":" + type + ":" + classifier;
        }
    }

    record Effective(MavenCoordinates coordinates, String packaging, Map<String, String> properties,
                     Map<String, Dep> management, List<Dep> dependencies, List<String> warnings, List<License> licenses, String supplier) {
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");
    private static final int MAX_PARENTS = 30;

    private final ArtifactFetcher fetcher;
    private final List<Repository> repositories;
    private final Map<MavenCoordinates, Effective> cache = new HashMap<>();
    private final Set<MavenCoordinates> inProgress = new HashSet<>();

    PomModels(final ArtifactFetcher fetcher, final List<Repository> repositories) {
        this.fetcher = fetcher;
        this.repositories = repositories;
    }

    Effective effective(final MavenCoordinates pom) {
        final MavenCoordinates key = pom.pom();
        final Effective known = cache.get(key);
        if (known != null) {
            return known;
        }
        if (!inProgress.add(key)) {
            throw new ResolveException("the poms import each other in a cycle at " + key);
        }
        try {
            final Effective built = build(key);
            cache.put(key, built);
            return built;
        } finally {
            inProgress.remove(key);
        }
    }

    private RawPom read(final MavenCoordinates pom) {
        final ArtifactFetcher.Fetched fetched = fetcher.fetch(pom, repositories);
        try {
            return RawPom.read(fetched.file());
        } catch (final IOException e) {
            throw new ResolveException("cannot read the pom of " + pom + ": " + e.getMessage(), e);
        }
    }

    private Effective build(final MavenCoordinates pom) {
        // child first: [pom, parent, grandparent, ...]
        final List<RawPom> chain = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        MavenCoordinates at = pom;
        while (true) {
            if (chain.size() >= MAX_PARENTS || !seen.add(at.toString())) {
                throw new ResolveException("the parents of the pom of " + pom + " are in a cycle or more than " + MAX_PARENTS + " deep");
            }
            final RawPom raw = read(at);
            chain.add(raw);
            if (raw.parent() == null) {
                break;
            }
            final RawPom.Parent parent = raw.parent();
            if (parent.groupId() == null || parent.artifactId() == null || parent.version() == null) {
                throw new ResolveException("the parent of " + at + " has no groupId, artifactId and version");
            }
            at = new MavenCoordinates(parent.groupId(), parent.artifactId(), parent.version(), null, "pom");
        }

        final RawPom own = chain.get(0);
        final RawPom.Parent parent = own.parent();
        final String groupId = first(own.groupId(), parent != null ? parent.groupId() : null, pom.groupId());
        final String version = first(own.version(), parent != null ? parent.version() : null, pom.version());
        final String packaging = own.packaging() != null ? own.packaging() : "jar";

        // the properties: the root of the chain first, so that a child overrides its parent; then what the pom itself provides
        final Map<String, String> properties = new LinkedHashMap<>();
        for (int i = chain.size() - 1; i >= 0; i--) {
            properties.putAll(chain.get(i).properties());
        }
        properties.put("project.groupId", groupId);
        properties.put("project.artifactId", pom.artifactId());
        properties.put("project.version", version);
        properties.put("project.packaging", packaging);
        properties.put("pom.groupId", groupId);
        properties.put("pom.version", version);
        properties.put("groupId", groupId);
        properties.put("version", version);
        if (parent != null) {
            properties.put("project.parent.groupId", parent.groupId());
            properties.put("project.parent.version", parent.version());
            properties.put("parent.groupId", parent.groupId());
            properties.put("parent.version", parent.version());
        }

        // a pom may write its own version with a property (the presets of bytedeco: 22.1.8-${project.parent.version})
        final String resolvedVersion = fill(version, properties);

        final List<String> warnings = new ArrayList<>();
        final Map<String, Dep> management = new LinkedHashMap<>();
        final Map<String, Dep> declared = new LinkedHashMap<>();
        final List<Dep> imports = new ArrayList<>();
        for (int i = chain.size() - 1; i >= 0; i--) {
            final RawPom raw = chain.get(i);
            if (raw.profilesWithDependencies()) {
                warnings.add("the pom of " + (i == 0 ? pom.toString() : "its parent") + " has profiles with dependencies; profiles are not used");
            }
            for (final RawPom.Dependency d : raw.management()) {
                final Dep dep = interpolated(d, properties, pom);
                if ("import".equals(dep.scope()) && "pom".equals(dep.type())) {
                    imports.add(dep);
                } else {
                    management.put(dep.key(), dep);
                }
            }
            for (final RawPom.Dependency d : raw.dependencies()) {
                final Dep dep = interpolated(d, properties, pom);
                declared.put(dep.key(), dep);
            }
        }

        // BOMs: what the pom manages itself wins over what it imports, and an earlier import over a later one
        for (final Dep bom : imports) {
            if (bom.version() == null || bom.version().contains("${")) {
                throw new ResolveException("the import of " + bom.groupId() + ":" + bom.artifactId() + " in the pom of " + pom + " has no usable version");
            }
            final Effective imported = effective(new MavenCoordinates(bom.groupId(), bom.artifactId(), bom.version(), null, "pom"));
            imported.management().forEach(management::putIfAbsent);
            warnings.addAll(imported.warnings());
        }

        // the management gives the dependencies the version, scope and exclusions they leave out
        final List<Dep> dependencies = new ArrayList<>();
        for (final Dep d : declared.values()) {
            final Dep managed = management.get(d.key());
            final List<Exclusion> exclusions = new ArrayList<>(d.exclusions());
            if (managed != null) {
                managed.exclusions().stream().filter(e -> !exclusions.contains(e)).forEach(exclusions::add);
            }
            dependencies.add(new Dep(d.groupId(), d.artifactId(),
                    d.version() != null ? d.version() : managed != null ? managed.version() : null,
                    d.scope() != null ? d.scope() : managed != null && managed.scope() != null ? managed.scope() : "compile",
                    d.type(), d.classifier(), d.optional(), List.copyOf(exclusions)));
        }

        // licenses and organization are inherited: those of the nearest pom of the chain that names any
        final List<License> licenses = chain.stream().map(RawPom::licenses).filter(l -> !l.isEmpty()).findFirst().orElse(List.of()).stream()
                .map(l -> new License(line(l.name(), properties), line(l.url(), properties))).toList();
        final String supplier = chain.stream().map(RawPom::organization).filter(o -> o != null).findFirst().orElse(null);

        return new Effective(new MavenCoordinates(groupId, pom.artifactId(), resolvedVersion, null, "pom"), packaging,
                Map.copyOf(properties), management, List.copyOf(dependencies), List.copyOf(warnings), licenses, line(supplier, properties));
    }

    /** The text on one line with its properties filled in, or null: what a pom says goes into a line of nabu.lock. */
    private static String line(final String text, final Map<String, String> properties) {
        if (text == null) {
            return null;
        }
        final String filled = fill(text, properties).replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        return filled.isEmpty() || filled.contains("${") ? null : filled;
    }

    private static Dep interpolated(final RawPom.Dependency d, final Map<String, String> properties, final MavenCoordinates pom) {
        final String type = fill(d.type() != null ? d.type() : "jar", properties);
        return new Dep(
                required(fill(d.groupId(), properties), "groupId", d, pom),
                required(fill(d.artifactId(), properties), "artifactId", d, pom),
                fill(d.version(), properties),
                fill(d.scope(), properties),
                type,
                d.classifier() == null ? "" : fill(d.classifier(), properties),
                d.optional(),
                d.exclusions());
    }

    private static String required(final String value, final String what, final RawPom.Dependency d, final MavenCoordinates pom) {
        if (value == null || value.contains("${")) {
            throw new ResolveException("the pom of " + pom + " has a dependency " + d.groupId() + ":" + d.artifactId()
                    + " whose " + what + " is not known" + (value != null ? " (" + value + ")" : ""));
        }
        return value;
    }

    /** Replaces {@code ${name}} by its value, also when the value holds a placeholder itself; an unknown name stays as it is. */
    static String fill(final String text, final Map<String, String> properties) {
        if (text == null || !text.contains("${")) {
            return text;
        }
        String current = text;
        for (int round = 0; round < 12 && current.contains("${"); round++) {
            final Matcher matcher = PLACEHOLDER.matcher(current);
            final StringBuilder out = new StringBuilder();
            boolean changed = false;
            while (matcher.find()) {
                final String value = properties.get(matcher.group(1));
                if (value != null) {
                    changed = true;
                    matcher.appendReplacement(out, Matcher.quoteReplacement(value));
                } else {
                    matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group()));
                }
            }
            matcher.appendTail(out);
            current = out.toString();
            if (!changed) {
                break;
            }
        }
        return current;
    }

    private static String first(final String... values) {
        for (final String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }
}
