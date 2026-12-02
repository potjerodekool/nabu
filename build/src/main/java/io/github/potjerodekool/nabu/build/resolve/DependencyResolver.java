package io.github.potjerodekool.nabu.build.resolve;

import io.github.potjerodekool.tools.model.Repository;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the artifacts a module needs: its own dependencies and what they need, as Maven does.
 *
 * <ul>
 *   <li><b>Mediation:</b> when an artifact is reached by several paths with different versions, the version of the path that is
 *       nearest to the module wins; at the same distance the one that is declared first. What the losing version needs is not used.</li>
 *   <li><b>Scopes:</b> {@code test} and {@code provided} dependencies of a dependency are not passed on, and a {@code runtime}
 *       dependency makes what it needs {@code runtime}. An artifact that is reached by several scopes gets the widest.</li>
 *   <li>An {@code optional} dependency of a dependency is left out, and an exclusion ({@code *} for all) takes an artifact and
 *       everything below it out of the subtree of the dependency that declares it.</li>
 *   <li>The version of a dependency may be a range; the highest version that fits is taken ({@link VersionRange}).</li>
 * </ul>
 *
 * <p>The order of the result is the order in which Maven puts them on a class path: depth first, in the order of declaration.
 * What is not done: the {@code dependencyManagement} of the module itself (there is none yet), snapshots, relocation.
 */
public final class DependencyResolver {

    /** A dependency of the module. */
    public record Root(String groupId, String artifactId, String version, String scope, List<Exclusion> exclusions) {
        public Root(final String groupId, final String artifactId, final String version, final String scope) {
            this(groupId, artifactId, version, scope, List.of());
        }
    }

    /**
     * One artifact of the result.
     *
     * @param file        the jar in the cache, null for an artifact of type pom
     * @param requestedBy how it was reached: {@code guava <- module}
     */
    public record Resolved(MavenCoordinates coordinates, String scope, Path file, String sha256, String repository, String requestedBy) {
    }

    public record Resolution(List<Resolved> artifacts, List<String> warnings) {
    }

    private static final class Node {
        final MavenCoordinates coordinates;
        final String declaredScope;
        final Node parent;
        final List<Exclusion> exclusions;
        final List<Node> children = new ArrayList<>();

        Node(final MavenCoordinates coordinates, final String declaredScope, final Node parent, final List<Exclusion> exclusions) {
            this.coordinates = coordinates;
            this.declaredScope = declaredScope;
            this.parent = parent;
            this.exclusions = exclusions;
        }

        String key() {
            return coordinates.groupId() + ":" + coordinates.artifactId() + ":" + coordinates.extension() + ":"
                    + (coordinates.classifier() == null ? "" : coordinates.classifier());
        }

        String path() {
            final StringBuilder sb = new StringBuilder(coordinates.groupId() + ":" + coordinates.artifactId() + ":" + coordinates.version());
            for (Node n = parent; n != null; n = n.parent) {
                sb.append(" <- ").append(n.coordinates.groupId()).append(':').append(n.coordinates.artifactId())
                        .append(':').append(n.coordinates.version());
            }
            return sb.append(" <- the module").toString();
        }
    }

    private final ArtifactFetcher fetcher;
    private final List<Repository> repositories;

    public DependencyResolver(final ArtifactFetcher fetcher, final List<Repository> repositories) {
        this.fetcher = fetcher;
        this.repositories = repositories;
    }

    public Resolution resolve(final List<Root> roots) {
        final PomModels models = new PomModels(fetcher, repositories);
        final Map<String, Node> winners = new HashMap<>();
        final List<Edge> edges = new ArrayList<>();
        final Set<String> warnings = new LinkedHashSet<>();
        final List<Node> top = new ArrayList<>();
        final Deque<Node> queue = new ArrayDeque<>();

        for (final Root root : roots) {
            final String scope = root.scope() == null ? "compile" : root.scope();
            checkScope(scope, root.groupId() + ":" + root.artifactId());
            final Node node = new Node(coordinatesOf(root.groupId(), root.artifactId(), root.version(), "jar", "", "the module"),
                    scope, null, root.exclusions());
            top.add(node);
            queue.add(node);
        }

        while (!queue.isEmpty()) {
            final Node node = queue.poll();
            final String key = node.key();
            edges.add(new Edge(node.parent == null ? null : node.parent.key(), key, node.declaredScope));
            final Node winner = winners.get(key);
            if (winner != null) {
                continue; // reached before, by a path that is as near or nearer: its version stands
            }
            winners.put(key, node);
            if (node.parent != null) {
                node.parent.children.add(node);
            }

            final PomModels.Effective pom = models.effective(node.coordinates.pom());
            warnings.addAll(pom.warnings());
            for (final PomModels.Dep d : pom.dependencies()) {
                if (d.optional() || isExcluded(node.exclusions, d)) {
                    continue;
                }
                final String scope = d.scope();
                checkScope(scope, pom.coordinates() + " dependency " + d.groupId() + ":" + d.artifactId());
                if (scope.equals("provided") || scope.equals("test")) {
                    continue; // what a dependency needs only to be compiled or tested is not passed on
                }
                if (d.version() == null || d.version().contains("${")) {
                    throw new ResolveException("the pom of " + pom.coordinates() + " has a dependency " + d.groupId() + ":" + d.artifactId()
                            + " without a version (and nothing manages it)");
                }
                final List<Exclusion> exclusions = new ArrayList<>(node.exclusions);
                exclusions.addAll(d.exclusions());
                queue.add(new Node(coordinatesOf(d.groupId(), d.artifactId(), d.version(), d.type(), d.classifier(), pom.coordinates().toString()),
                        scope, node, List.copyOf(exclusions)));
            }
        }

        // the winners, depth first in the order of declaration
        final Map<String, String> scopes = finalScopes(edges);
        final List<Resolved> result = new ArrayList<>();
        for (final Node node : top) {
            if (winners.get(node.key()) == node) {
                collect(node, scopes, result);
            }
        }
        return new Resolution(List.copyOf(result), List.copyOf(warnings));
    }

    private void collect(final Node node, final Map<String, String> scopes, final List<Resolved> out) {
        final String scope = scopes.get(node.key());
        if ("pom".equals(node.coordinates.extension())) {
            out.add(new Resolved(node.coordinates, scope, null, null, null, node.path()));
        } else {
            final ArtifactFetcher.Fetched fetched = fetcher.fetch(node.coordinates, repositories);
            out.add(new Resolved(node.coordinates, scope, fetched.file(), fetched.sha256(), fetched.repository(), node.path()));
        }
        for (final Node child : node.children) {
            collect(child, scopes, out);
        }
    }

    /** Nodes are made with a version that may be a range; here it becomes one version. */
    private MavenCoordinates coordinatesOf(final String groupId, final String artifactId, final String version, final String type,
                                           final String classifier, final String declaredIn) {
        final String chosen;
        try {
            final VersionRange range = VersionRange.parse(version);
            if (range.isPlain()) {
                chosen = version.strip();
            } else {
                chosen = range.select(fetcher.versions(groupId, artifactId, repositories))
                        .orElseThrow(() -> new ResolveException("no version of " + groupId + ":" + artifactId + " fits " + version
                                + " (asked for by " + declaredIn + ")"))
                        .toString();
            }
        } catch (final IllegalArgumentException e) {
            throw new ResolveException("the version of " + groupId + ":" + artifactId + " in " + declaredIn + ": " + e.getMessage(), e);
        }
        return switch (type) {
            case "jar", "bundle", "ejb", "maven-plugin" -> new MavenCoordinates(groupId, artifactId, chosen, emptyToNull(classifier), "jar");
            case "test-jar" -> new MavenCoordinates(groupId, artifactId, chosen, "tests", "jar");
            case "pom" -> new MavenCoordinates(groupId, artifactId, chosen, null, "pom");
            default -> throw new ResolveException("the dependency " + groupId + ":" + artifactId + " in " + declaredIn
                    + " has type " + type + ", which is not supported (jar, test-jar, bundle, ejb and pom are)");
        };
    }

    private static String emptyToNull(final String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static boolean isExcluded(final List<Exclusion> exclusions, final PomModels.Dep d) {
        for (final Exclusion e : exclusions) {
            if (("*".equals(e.groupId()) || d.groupId().equals(e.groupId())) && ("*".equals(e.artifactId()) || d.artifactId().equals(e.artifactId()))) {
                return true;
            }
        }
        return false;
    }

    private static void checkScope(final String scope, final String what) {
        switch (scope) {
            case "compile", "runtime", "provided", "test" -> {
            }
            case "system" -> throw new ResolveException(what + " has scope system, which is not supported");
            default -> throw new ResolveException(what + " has the unknown scope " + scope);
        }
    }

    /** One way in which an artifact is reached: from the artifact {@code parent} (null: the module), as {@code declaredScope}. */
    private record Edge(String parent, String child, String declaredScope) {
    }

    /**
     * The scope of every artifact: the widest of the scopes in which the paths to it deliver it. The scope of a path depends on the
     * scope of the artifact it comes from, which can itself become wider when another path to it is found, so this repeats until
     * nothing changes.
     */
    private static Map<String, String> finalScopes(final List<Edge> edges) {
        final Map<String, String> scopes = new HashMap<>();
        boolean changed = true;
        for (int round = 0; changed && round < 100; round++) {
            changed = false;
            final Map<String, Set<String>> reached = new HashMap<>();
            for (final Edge e : edges) {
                final String viaParent = e.parent() == null ? e.declaredScope() : scopes.get(e.parent()) == null ? null : passedOn(scopes.get(e.parent()), e.declaredScope());
                if (viaParent != null) {
                    reached.computeIfAbsent(e.child(), k -> new LinkedHashSet<>()).add(viaParent);
                }
            }
            for (final var entry : reached.entrySet()) {
                final String scope = widest(entry.getValue());
                if (!scope.equals(scopes.put(entry.getKey(), scope))) {
                    changed = true;
                }
            }
        }
        return scopes;
    }

    /** The scope of an artifact that is delivered by an artifact of {@code parentScope} and declared with {@code declaredScope}. */
    static String passedOn(final String parentScope, final String declaredScope) {
        return switch (parentScope) {
            case "compile" -> declaredScope;
            case "runtime" -> "runtime";
            default -> parentScope; // provided and test stay what they are
        };
    }

    /** The widest of the scopes in which an artifact is needed: compile, else provided together with runtime, ... */
    static String widest(final Set<String> scopes) {
        if (scopes.contains("compile") || (scopes.contains("provided") && scopes.contains("runtime"))) {
            return "compile";
        }
        if (scopes.contains("provided")) {
            return "provided";
        }
        if (scopes.contains("runtime")) {
            return "runtime";
        }
        return "test";
    }
}
