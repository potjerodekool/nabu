package io.github.potjerodekool.nabu.security.sbom;

import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.ProjectException;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.NativeSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Makes the SBOM of one module of a project from {@code project.toml}, the {@code module.toml} of the module and {@code nabu.lock}.
 * Every locked artifact of the module is a component with the hash of the lock. The lock is a flat list in class path order, so the
 * module depends on all of them and nothing is said about what depends on what (the property {@code nabu:graph} is {@code flat}).
 *
 * <p>Where the inventory is not complete this says so: for a native build the C runtime and the toolchain's libraries that are linked
 * into the executable, and the JDK classes that are compiled into it, are listed and marked, because their versions are not in the lock.
 */
public final class SbomGenerator {

    /** What the generator needs besides the files. */
    public record Options(String toolVersion, Instant timestamp, boolean nativeExecutable, String platform, String supplier) {

        public Options(final String toolVersion, final Instant timestamp, final boolean nativeExecutable, final String platform) {
            this(toolVersion, timestamp, nativeExecutable, platform, null);
        }

        /** The supplier of the product itself ({@code sbom.supplier} of the policy), or null. */
        public Options withSupplier(final String name) {
            return new Options(toolVersion, timestamp, nativeExecutable, platform, name);
        }
    }

    private SbomGenerator() {
    }

    /** The names of the modules of the project, in the order of project.toml. */
    public static List<String> moduleNames(final Path projectDirectory) {
        final var projectFile = projectDirectory.resolve("project.toml");
        try {
            return Parser.parseProject(projectFile).modules().stream().map(Module::name).toList();
        } catch (final ProjectException e) {
            throw new SbomException(e.getMessage());
        }
    }

    /** @param moduleName the module, or null if the project has one module */
    public static Bom generate(final Path projectDirectory, final String moduleName, final Options options) {
        final var projectFile = projectDirectory.resolve("project.toml");
        if (!Files.exists(projectFile)) {
            throw new SbomException(projectFile + " does not exist (give the directory of the project with --project)");
        }
        final List<Module> modules;
        try {
            modules = Parser.parseProject(projectFile).modules();
        } catch (final ProjectException e) {
            throw new SbomException(e.getMessage());
        }
        final var module = select(modules, moduleName, projectFile);

        final var lockFile = projectDirectory.resolve("nabu.lock");
        if (!Files.exists(lockFile)) {
            throw new SbomException(lockFile + " does not exist: the SBOM is made from the lock, run nabu build first");
        }
        final var locks = LockReader.read(lockFile);
        final var own = locks.stream().filter(l -> l.name().equals(module.name())).findFirst().orElse(null);
        if (own == null) {
            throw new SbomException("nabu.lock has no entry for module " + module.name() + " (run nabu build first)");
        }

        final var components = new ArrayList<Component>();
        final var seen = new java.util.HashSet<String>();
        final var processors = locks.stream().filter(l -> l.name().equals(module.name() + ":processors")).findFirst().orElse(null);
        final var testRunner = locks.stream().filter(l -> l.name().equals(module.name() + ":junit-console")).findFirst().orElse(null);
        final var antlr = locks.stream().filter(l -> l.name().equals(module.name() + ":antlr")).findFirst().orElse(null);
        for (final var artifact : own.artifacts()) {
            add(components, seen, artifact, null);
        }
        if (processors != null) {
            for (final var artifact : processors.artifacts()) {
                add(components, seen, artifact, "annotation-processor");
            }
        }
        if (testRunner != null) {
            for (final var artifact : testRunner.artifacts()) {
                add(components, seen, artifact, "test-runner");
            }
        }
        if (antlr != null) {
            for (final var artifact : antlr.artifacts()) {
                add(components, seen, artifact, "code-generator");
            }
        }
        for (final var dependency : module.moduleDependencies()) {
            final var other = modules.stream().filter(m -> m.name().equals(dependency)).findFirst().orElse(null);
            final var properties = new LinkedHashMap<String, String>();
            properties.put("nabu:origin", "workspace");
            components.add(new Component("library", "module:" + dependency, null, dependency, other == null ? null : other.version(),
                    other == null ? null : "pkg:generic/" + dependency + "@" + other.version(), null, "required", null,
                    other == null ? "the module is not in the project" : null, properties));
        }
        if (options.nativeExecutable() || module.nativeSettings() != NativeSettings.NONE) {
            components.addAll(NativeComponents.of(options.toolVersion(), options.platform()));
        }

        final var subjectProperties = new LinkedHashMap<String, String>();
        subjectProperties.put("nabu:origin", "workspace");
        final var subject = new Component(module.mainClass() != null ? "application" : "library", "module:" + module.name(), null,
                module.name(), module.version(), "pkg:generic/" + module.name() + "@" + module.version(), null, null, null, null,
                subjectProperties, options.supplier(), List.of());
        final var properties = new LinkedHashMap<String, String>();
        properties.put("nabu:source", "nabu.lock");
        final var groups = java.util.stream.Stream.of(own, processors, testRunner, antlr).filter(java.util.Objects::nonNull).toList();
        final boolean recorded = groups.stream().flatMap(g -> g.artifacts().stream()).noneMatch(a -> a.by().isEmpty());
        if (recorded) {
            properties.put("nabu:graph", "resolved");
        } else {
            properties.put("nabu:graph", "flat");
            properties.put("nabu:graph-note", "nabu.lock does not record what depends on what (a lock of before format 3: resolve again with nabu build --update)");
        }
        final var incomplete = components.stream().filter(c -> c.incompleteReason() != null).count();
        properties.put("nabu:inventory", incomplete == 0 ? "complete as far as the lock goes" : "incomplete (" + incomplete + " components, see nabu:incomplete)");
        final var all = components.stream().map(Component::bomRef).toList();
        if (!recorded) {
            return new Bom(subject, components, all, "nabu", options.toolVersion(), options.timestamp(), properties);
        }
        final var graph = new LinkedHashMap<String, List<String>>();
        final var known = new java.util.HashSet<>(all);
        for (final var group : groups) {
            edges(graph, known, group);
        }
        // what the module itself declares; of the processors and tools only what the module does not already use
        final var direct = new java.util.LinkedHashSet<String>();
        final var used = own.artifacts().stream().map(LockedArtifact::purl).collect(java.util.stream.Collectors.toSet());
        for (final var group : groups) {
            group.artifacts().stream().filter(a -> a.by().contains("module") && (group == own || !used.contains(a.purl())))
                    .forEach(a -> direct.add(a.purl()));
        }
        for (final var dependency : module.moduleDependencies()) {
            direct.add("module:" + dependency);
            locks.stream().filter(l -> l.name().equals(dependency)).findFirst().ifPresent(other -> other.artifacts().stream()
                    .filter(a -> a.by().contains("module") && known.contains(a.purl()))
                    .forEach(a -> add(graph, "module:" + dependency, a.purl())));
        }
        // the modules of the workspace and the native parts
        components.stream().filter(c -> !c.properties().containsKey("nabu:scope")).forEach(c -> direct.add(c.bomRef()));
        return new Bom(subject, components, List.copyOf(direct), "nabu", options.toolVersion(), options.timestamp(), properties, graph);
    }

    private static void edges(final java.util.Map<String, List<String>> graph, final java.util.Set<String> known, final LockedModule group) {
        for (final var artifact : group.artifacts()) {
            for (final var parent : artifact.by()) {
                if (!parent.equals("module") && known.contains(parent) && known.contains(artifact.purl())) {
                    add(graph, parent, artifact.purl());
                }
            }
        }
    }

    private static void add(final java.util.Map<String, List<String>> graph, final String parent, final String child) {
        final var children = graph.computeIfAbsent(parent, key -> new ArrayList<>());
        if (!children.contains(child)) {
            children.add(child);
        }
    }

    private static Module select(final List<Module> modules, final String name, final Path projectFile) {
        if (name == null) {
            if (modules.size() == 1) {
                return modules.get(0);
            }
            throw new SbomException(projectFile + " has " + modules.size() + " modules; name one: " + modules.stream().map(Module::name).toList());
        }
        return modules.stream().filter(m -> m.name().equals(name)).findFirst()
                .orElseThrow(() -> new SbomException("no module " + name + " in " + projectFile + " (modules: "
                        + modules.stream().map(Module::name).toList() + ")"));
    }

    private static void add(final List<Component> components, final java.util.Set<String> seen, final LockedArtifact a, final String purpose) {
        final var ref = a.purl();
        if (!seen.add(ref)) {
            return;
        }
        final var properties = new LinkedHashMap<String, String>();
        properties.put("nabu:scope", a.scope());
        if (purpose != null) {
            properties.put("nabu:purpose", purpose);
        }
        if (a.classifier() != null) {
            properties.put("nabu:classifier", a.classifier());
        }
        final var scope = purpose != null ? "excluded" : switch (a.scope()) {
            case "compile", "runtime" -> "required";
            case "provided" -> "optional";
            default -> "excluded";
        };
        // what is not known is said, not guessed
        if (a.licenses().isEmpty()) {
            properties.put("nabu:license", "unknown");
        }
        if (a.supplier() == null) {
            properties.put("nabu:supplier", "unknown");
        }
        components.add(new Component("library", ref, a.groupId(), a.artifactId(), a.version(), ref, a.sha256(), scope, null, null, properties,
                a.supplier(), a.licenses()));
    }
}
