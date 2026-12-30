package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.ArtifactFetcher;
import io.github.potjerodekool.nabu.build.resolve.DependencyResolver;
import io.github.potjerodekool.nabu.build.resolve.MavenCoordinates;
import io.github.potjerodekool.nabu.build.resolve.ResolveException;
import io.github.potjerodekool.nabu.build.resolve.RepositoryCredentials;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Checks;
import io.github.potjerodekool.tools.Plugins;
import io.github.potjerodekool.tools.model.PluginDeclaration;
import io.github.potjerodekool.tools.ProjectException;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.Project;
import io.github.potjerodekool.tools.model.Repository;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Builds the modules of a workspace ({@code project.toml}) in the order of their dependencies on each other.
 *
 * <ul>
 *   <li>The dependencies of every module come from {@code nabu.lock} when it has them, and are resolved (and written to the lock) when it
 *       does not or when the build is asked to update. A lock that does not fit module.toml any more, or a jar whose hash is not the
 *       locked one, is an error.</li>
 *   <li>A module is compiled with its own dependencies, the jars of the modules it depends on and what those need in {@code compile}
 *       scope, on the class path. Dependencies of scope {@code test} are not resolved yet.</li>
 *   <li>A module whose sources, resources, module.toml and class path are what they were at its last build is not built again; because the
 *       jars are the same bytes for the same input, the modules that depend on it are not built again either.</li>
 * </ul>
 */
public final class WorkspaceBuilder {

    /**
     * @param offline use the local repository only
     * @param update  resolve again and write the lock, also for modules the lock has
     * @param locked  the lock must be there and complete: nothing is resolved and nabu.lock is not written (for a build on a server)
     * @param release the Java release to compile for, null: the minimum of the module
     * @param test    after building all modules, compile and run the tests of the modules that were asked for (all, when none was)
     * @param jobs    how many modules are compiled at the same time (modules that do not depend on each other); 0: the default, 1: one by one
     * @param selection which tests run, when tests are run
     */
    public record Options(boolean offline, boolean update, boolean locked, Integer release, boolean test, int jobs,
                          TestSelection selection) {
        public Options(final boolean offline, final boolean update, final boolean locked, final Integer release, final boolean test) {
            this(offline, update, locked, release, test, 0, TestSelection.ALL);
        }

        public Options(final boolean offline, final boolean update, final boolean locked, final Integer release) {
            this(offline, update, locked, release, false, 0, TestSelection.ALL);
        }

        public Options(final boolean offline, final boolean update, final Integer release) {
            this(offline, update, false, release, false, 0, TestSelection.ALL);
        }

        public static Options defaults() {
            return new Options(false, false, false, null, false, 0, TestSelection.ALL);
        }

        public Options withTest() {
            return new Options(offline, update, locked, release, true, jobs, selection);
        }

        public Options withJobs(final int jobs) {
            return new Options(offline, update, locked, release, test, jobs, selection);
        }

        public Options withSelection(final TestSelection selection) {
            return new Options(offline, update, locked, release, test, jobs, selection);
        }

        /**
         * The number of modules that are compiled at the same time: the processors, at most 4, and at most one per 512 MB of
         * heap. Measured with 8 modules of 1500 classes: 4 jobs finish in 151 s with a 2 GB heap (1 job: 206 s, needs 1 GB), but
         * with 1 GB or 1.5 GB the 4 jobs did not finish in 10 minutes (the collector runs all the time). {@code -j} overrides this.
         */
        int effectiveJobs() {
            if (jobs > 0) {
                return jobs;
            }
            final long byHeap = Math.max(1, Runtime.getRuntime().maxMemory() / (512L * 1024 * 1024));
            return (int) Math.max(1, Math.min(Math.min(4, byHeap), Runtime.getRuntime().availableProcessors()));
        }
    }

    public enum Status {BUILT, UP_TO_DATE}

    public record ModuleOutcome(String module, Status status, Path jar, List<String> messages) {
    }

    /** What happened to the tests of a module: {@code passed}, {@code failed} or {@code none} (the module has no test sources). */
    public record TestOutcome(String module, String result) {
    }

    public record Outcome(List<ModuleOutcome> modules, List<String> warnings, boolean lockWritten, List<TestOutcome> tests,
                          Map<String, List<Path>> runPaths) {
        public boolean testsFailed() {
            return tests.stream().anyMatch(t -> t.result().equals("failed"));
        }
    }

    /** What a module resolves to, as {@link #dependencies} reports it. */
    public record ModuleDependencies(String module, List<String> modules, List<DependencyResolver.Resolved> artifacts, List<String> warnings) {
    }

    private record ClasspathEntry(String key, Path file, String sha256) {
    }

    /** What a module offers the modules that depend on it. */
    private record Built(Path jar, String jarSha, List<ClasspathEntry> exports) {
    }

    private static final String STATE_VERSION = "nabu-build state 1";

    private final Path cacheRoot;
    private final Transport transport;
    private final PrintStream testOutput;
    private Path securityHome = Path.of(System.getProperty("user.home"), ".nabu");
    private Map<String, String> securityEnvironment = System.getenv();
    private Path securityData;

    /**
     * Where the security policy of the user and the vulnerability data are looked for (the default is {@code ~/.nabu}, the environment of
     * the process and the default data directory); for tests, which must not depend on the machine they run on.
     */
    public WorkspaceBuilder withSecurity(final Path nabuHome, final Map<String, String> environment, final Path data) {
        this.securityHome = nabuHome;
        this.securityEnvironment = environment;
        this.securityData = data;
        return this;
    }

    /** @param testOutput where the output of the tests goes */
    public WorkspaceBuilder(final Path cacheRoot, final Transport transport, final PrintStream testOutput) {
        this.cacheRoot = cacheRoot;
        this.transport = transport;
        this.testOutput = testOutput;
    }

    public WorkspaceBuilder(final Path cacheRoot, final Transport transport) {
        this(cacheRoot, transport, System.out);
    }

    public WorkspaceBuilder() {
        this(ArtifactFetcher.defaultCache(), new Transport.Default(RepositoryCredentials.ofUser()));
    }

    /**
     * @param only the names of the modules to build, with the modules they depend on; empty: all
     */
    public Outcome build(final Path projectFile, final List<String> only, final Options options) {
        if (options.locked() && options.update()) {
            throw new BuildException("--locked and --update cannot be combined: one forbids what the other does");
        }
        final Project project;
        try {
            project = Parser.parseProject(projectFile);
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        final List<String> problems = Checks.check(project, Runtime.version().feature());
        if (!problems.isEmpty()) {
            throw new BuildException(projectFile + ":\n  " + String.join("\n  ", problems));
        }
        final List<Module> order = select(Checks.order(project), only);

        final Path lockPath = projectFile.toAbsolutePath().resolveSibling(LockFile.NAME);
        LockFile lock = Files.isRegularFile(lockPath) ? LockFile.read(lockPath) : LockFile.empty();
        boolean lockWritten = false;

        final ArtifactFetcher fetcher = new ArtifactFetcher(cacheRoot, transport, new ArtifactFetcher.Options(options.offline(), false));
        final List<ModuleOutcome> outcomes = new ArrayList<>();
        final Set<String> warnings = new LinkedHashSet<>();
        final List<TestOutcome> tests = new ArrayList<>();

        // pass 1, one by one: what every module depends on (resolving writes the lock, so this is not done at the same time)
        final Map<String, Resolved> resolvedOf = new LinkedHashMap<>();
        final Set<String> pluginGroups = new LinkedHashSet<>();
        for (final Module module : order) {
            final List<Repository> repositories = repositories(module, project);
            final String declared = declared(module, project, repositories);

            // 1. the dependencies: from the lock, or resolved
            final List<LockFile.Artifact> artifacts;
            final Map<String, Path> files = new LinkedHashMap<>();
            final LockFile.ModuleLock locked = lock.module(module.name());
            if (locked != null && !options.update()) {
                if (!locked.declared().equals(declared)) {
                    throw new BuildException(LockFile.NAME + " is out of date for module " + module.name()
                            + ": its dependencies or repositories are not what they were when the lock was written. Run the build with --update.");
                }
                artifacts = locked.artifacts();
                for (final LockFile.Artifact a : artifacts) {
                    final ArtifactFetcher.Fetched fetched = fetch(fetcher, a.coordinates(), repositories, module);
                    if (!fetched.sha256().equals(a.sha256())) {
                        throw new BuildException(module.name() + ": " + a.coordinates() + " is not the file the lock has: the lock says sha256 "
                                + a.sha256() + ", " + fetched.repository() + " gave " + fetched.sha256() + " (" + fetched.file()
                                + "). If the artifact was republished on purpose, run the build with --update.");
                    }
                    files.put(a.coordinates().toString(), fetched.file());
                }
            } else {
                if (options.locked()) {
                    throw new BuildException(module.name() + ": " + (options.update() ? "--update" : LockFile.NAME + " has no entry for this module")
                            + " would resolve and write the lock, which --locked does not allow");
                }
                final List<DependencyResolver.Root> roots = roots(module);
                final DependencyResolver.Resolution resolution;
                try {
                    resolution = new DependencyResolver(fetcher, repositories).resolve(roots, management(module, project));
                } catch (final ResolveException e) {
                    throw new BuildException(module.name() + ": " + e.getMessage(), e);
                }
                warnings.addAll(resolution.warnings());
                artifacts = new ArrayList<>();
                for (final DependencyResolver.Resolved r : resolution.artifacts()) {
                    if (r.file() != null) {
                        artifacts.add(new LockFile.Artifact(r.coordinates(), r.scope(), r.sha256(), r.by(), r.licenses(), r.supplier()));
                        files.put(r.coordinates().toString(), r.file());
                    }
                }
                lock = lock.with(new LockFile.ModuleLock(module.name(), declared, List.copyOf(artifacts)));
                lock.write(lockPath);
                lockWritten = true;
            }

            // 1b. the annotation processors: resolved on their own (as Maven does for annotationProcessorPaths), not on the class path
            final List<ClasspathEntry> processors = new ArrayList<>();
            if (!module.annotationProcessors().isEmpty()) {
                final LockBox box = new LockBox(lock, lockWritten, lockPath);
                final DependencyResolver.Management management = management(module, project);
                final StringBuilder text = new StringBuilder();
                module.annotationProcessors().forEach(d -> text.append("processor ").append(d.groupId()).append(':').append(d.artifactId())
                        .append(':').append(d.version()).append('\n'));
                text.append(declared);
                final List<DependencyResolver.Root> processorRoots = module.annotationProcessors().stream()
                        .map(d -> new DependencyResolver.Root(d.groupId(), d.artifactId(), d.version(), "compile")).toList();
                for (final LockFile.Artifact a : lockedGroup(module, module.name() + ":processors", sha256(text.toString().getBytes(StandardCharsets.UTF_8)),
                        processorRoots, management, "the annotation processors", options, fetcher, repositories, box, files)) {
                    processors.add(new ClasspathEntry(key(a.coordinates()), files.get(a.coordinates().toString()), a.sha256()));
                }
                lock = box.lock;
                lockWritten = box.written;
            }

            // 1b'. the compiler plugins: resolved on their own like the processors, with the versions they ask for (no dependency management of
            // the project: a plugin is a tool, as the ANTLR generator is). They run inside the compiler, so they must be signed: checked after this pass
            final List<ClasspathEntry> plugins = new ArrayList<>();
            final List<PluginDeclaration> declaredPlugins;
            try {
                declaredPlugins = Plugins.of(project, module);
            } catch (final ProjectException e) {
                throw new BuildException(e.getMessage(), e);
            }
            if (!declaredPlugins.isEmpty()) {
                final LockBox box = new LockBox(lock, lockWritten, lockPath);
                final StringBuilder text = new StringBuilder();
                declaredPlugins.forEach(p -> text.append("plugin ").append(p.key()).append(':').append(p.version()).append('\n'));
                text.append(declared);
                final List<DependencyResolver.Root> pluginRoots = new ArrayList<>();
                // the repositories of the project first: a repository of the marketplace only adds what they do not have
                final List<Repository> pluginRepositories = new ArrayList<>(repositories);
                final List<LockFile.LockedPlugin> mavenPlugins = new ArrayList<>();
                final List<LockFile.LockedPlugin> githubPlugins = new ArrayList<>();
                for (final PluginDeclaration p : declaredPlugins) {
                    if (!p.marketplace()) {
                        pluginRoots.add(new DependencyResolver.Root(p.groupId(), p.artifactId(), p.version(), "compile"));
                        continue;
                    }
                    final LockFile.LockedPlugin found = marketplacePlugin(module, p, options, box, warnings);
                    if (found.source().equals("maven")) {
                        final MavenCoordinates c = MarketplaceLock.coordinates(found);
                        pluginRoots.add(new DependencyResolver.Root(c.groupId(), c.artifactId(), c.version(), "compile"));
                        // the name is that of no repository of a project, so no login of the user goes there
                        pluginRepositories.add(new Repository("marketplace:" + found.id(), found.url()));
                        mavenPlugins.add(found);
                    } else {
                        githubPlugins.add(found);
                    }
                }
                if (!pluginRoots.isEmpty()) {
                    final String group = module.name() + PLUGINS;
                    for (final LockFile.Artifact a : lockedGroup(module, group, sha256(text.toString().getBytes(StandardCharsets.UTF_8)),
                            pluginRoots, DependencyResolver.Management.NONE, "the compiler plugins", options, fetcher, pluginRepositories, box, files)) {
                        plugins.add(new ClasspathEntry(key(a.coordinates()), files.get(a.coordinates().toString()), a.sha256()));
                    }
                    pluginGroups.add(group);
                }
                for (final LockFile.LockedPlugin p : mavenPlugins) {
                    final LockFile.ModuleLock group = box.lock.module(module.name() + PLUGINS);
                    final String wanted = MarketplaceLock.coordinates(p).toString();
                    if (group.artifacts().stream().noneMatch(a -> a.coordinates().toString().equals(wanted) && a.sha256().equals(p.sha256()))) {
                        throw new BuildException(module.name() + ": " + wanted + " is not the file that the marketplace checked for " + p.id()
                                + " (sha256 " + p.sha256() + ")");
                    }
                    MarketplaceLock.checkId(p.id(), List.of(files.get(wanted)));
                }
                // the zip of a release is signed as a whole: its jars are not artifacts of the lock, the plugin line has their hash
                for (final LockFile.LockedPlugin p : githubPlugins) {
                    final List<Path> jars = GitHubPlugin.jars(p, cacheRoot, transport, options.offline());
                    MarketplaceLock.checkId(p.id(), jars);
                    for (final Path jar : jars) {
                        plugins.add(new ClasspathEntry("plugin:" + p.id() + ":" + jar.getFileName(), jar, p.sha256()));
                    }
                }
                lock = box.lock;
                lockWritten = box.written;
            }

            // 1c. the ANTLR generator: code that the build runs, so it is in the lock and seen by the security gate too
            final List<Path> antlrTool = new ArrayList<>();
            if (module.antlr() != null) {
                final LockBox box = new LockBox(lock, lockWritten, lockPath);
                final String version = module.antlr().version();
                final String text = "antlr " + version + "\n" + declared;
                for (final LockFile.Artifact a : lockedGroup(module, module.name() + ":antlr", sha256(text.getBytes(StandardCharsets.UTF_8)),
                        List.of(new DependencyResolver.Root("org.antlr", "antlr4", version, "compile")), DependencyResolver.Management.NONE,
                        "the ANTLR generator", options, fetcher, repositories, box, files)) {
                    antlrTool.add(files.get(a.coordinates().toString()));
                }
                lock = box.lock;
                lockWritten = box.written;
            }

            // 1d. the test launcher, when tests are run: it executes code, so it must be fetched (and its signatures kept) before the security gate looks at the lock,
            // not after it. If it cannot be had now, the test step reports that, as it always did.
            if (options.test() && (only.isEmpty() || only.contains(module.name()))) {
                final String platform = platformVersion(artifacts);
                if (platform != null) {
                    final LockBox box = new LockBox(lock, lockWritten, lockPath);
                    try {
                        consoleArtifacts(module, options, fetcher, repositories, box, files, platform);
                        lock = box.lock;
                        lockWritten = box.written;
                    } catch (final BuildException e) {
                        warnings.add(module.name() + ": the test launcher could not be fetched before the security gate: " + e.getMessage());
                    }
                }
            }

            resolvedOf.put(module.name(), new Resolved(artifacts, files, processors, antlrTool,
                    SecurityOnly.all(plugins.stream().map(ClasspathEntry::file).toList()) ? List.of() : plugins));
        }

        // the compiler plugins and their libraries run inside the compiler: every one of them must be signed by a pinned key, whatever the policy asks of
        // the other dependencies
        pluginSignatures(projectFile, pluginGroups);

        // the security gate: the lock is complete and checked here, and nothing is compiled or packed before the gate has judged. Every
        // command that builds (build, test, run, native) comes through this method, so there is no way round it except the policy.
        final boolean fullGate = securityGate(projectFile, order, warnings);

        // pass 2: compile the modules; modules that do not depend on each other at the same time
        final Map<String, Built> built = new ConcurrentHashMap<>();
        final Map<String, Map<String, Path>> runtimeOf = new ConcurrentHashMap<>();
        final Map<String, Compiled> compiledOf = compileAll(order, resolvedOf, options, built, runtimeOf);
        final Map<String, List<Path>> runPaths = new LinkedHashMap<>();
        for (final Module module : order) {
            final Compiled compiled = compiledOf.get(module.name());
            outcomes.add(compiled.outcome());
            runPaths.put(module.name(), List.copyOf(runtimeOf.get(module.name()).values()));
        }

        // gates.build.full: the whole gate, now that there are classes to analyse; a build that it blocks leaves no jar
        if (fullGate) {
            fullSecurityGate(projectFile, order, compiledOf.values().stream().map(c -> c.outcome().jar()).toList(), warnings);
        }

        // pass 3, one by one: the tests of the modules that were asked for
        if (options.test()) {
            for (final Module module : order) {
                if (!only.isEmpty() && !only.contains(module.name())) {
                    continue;
                }
                final Resolved resolved = resolvedOf.get(module.name());
                final Compiled compiled = compiledOf.get(module.name());
                final LockBox box = new LockBox(lock, lockWritten, lockPath);
                // what only the tests need of the workspace: those modules, with what they need to run
                final Map<String, Path> testModules = new LinkedHashMap<>();
                for (final String dependency : module.testModuleDependencies()) {
                    runtimeOf.get(dependency).forEach(testModules::putIfAbsent);
                    built.get(dependency).exports().forEach(e -> testModules.putIfAbsent(e.key(), e.file()));
                }
                for (final String dependency : module.moduleDependencies()) {
                    runtimeOf.get(dependency).forEach(testModules::putIfAbsent);
                }
                tests.add(runTests(module, project, options, fetcher, repositories(module, project), box, resolved.artifacts(), resolved.files(),
                        compiled.outcome().jar(), compiled.classpath(), testModules, resolved.processors(), resolved.plugins(), warnings));
                lock = box.lock;
                lockWritten = box.written;
            }
        }
        return new Outcome(List.copyOf(outcomes), List.copyOf(warnings), lockWritten, List.copyOf(tests), runPaths);
    }

    private void fullSecurityGate(final Path projectFile, final List<Module> order, final List<Path> jars, final Set<String> warnings) {
        final io.github.potjerodekool.nabu.security.gate.BuildGate.Result result;
        try {
            result = io.github.potjerodekool.nabu.security.gate.BuildGate.run(projectFile.toAbsolutePath().getParent(),
                    order.stream().map(Module::name).toList(), io.github.potjerodekool.nabu.security.GatePhase.BUILD, securityHome, securityEnvironment,
                    securityData, "nabu", java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        } catch (final io.github.potjerodekool.nabu.security.policy.PolicyException | io.github.potjerodekool.nabu.security.sbom.SbomException
                       | IllegalStateException e) {
            deleteJars(jars);
            throw new BuildException("security: " + e.getMessage(), e);
        }
        if (result.blocks()) {
            deleteJars(jars);
            throw blocked(result);
        }
        if (result.active()) {
            result.judgement().gate().reasons().forEach(r -> warnings.add("security: " + result.judgement().gate().outcome() + ": " + r));
        }
    }

    private static void deleteJars(final List<Path> jars) {
        for (final Path jar : jars) {
            try {
                java.nio.file.Files.deleteIfExists(jar);
            } catch (final java.io.IOException e) {
                throw new BuildException("security: the gate blocks and " + jar + " cannot be removed: " + e.getMessage(), e);
            }
        }
    }

    private static BuildException blocked(final io.github.potjerodekool.nabu.security.gate.BuildGate.Result result) {
        final var gate = result.judgement().gate();
        return new BuildException("the security gate of the build blocks (" + gate.outcome() + "):\n  " + String.join("\n  ", gate.reasons())
                + "\nThe policy decides what blocks (gates.build in [security]); an exception needs a reason, an owner and an expiry date. "
                + "The result is in " + io.github.potjerodekool.nabu.security.gate.BuildGate.LAST_RESULT + " (nabu security status).");
    }

    /** The gate before anything is compiled. @return true if the policy asks for the whole gate after compiling */
    private boolean securityGate(final Path projectFile, final List<Module> order, final Set<String> warnings) {
        final io.github.potjerodekool.nabu.security.gate.BuildGate.Result result;
        try {
            result = io.github.potjerodekool.nabu.security.gate.BuildGate.runForBuild(projectFile.toAbsolutePath().getParent(),
                    order.stream().map(Module::name).toList(), securityHome, securityEnvironment,
                    securityData, "nabu", java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        } catch (final io.github.potjerodekool.nabu.security.policy.PolicyException | io.github.potjerodekool.nabu.security.sbom.SbomException
                       | IllegalStateException e) {
            // a policy that cannot be read is not "no policy": the build does not go on without knowing what it has to meet
            throw new BuildException("security: " + e.getMessage(), e);
        }
        if (!result.active()) {
            // without a policy there is no gate, but a key that nabu.lock pins still says who may sign
            final var broken = io.github.potjerodekool.nabu.security.gate.SignatureGate.brokenPinnedSignatures(projectFile.toAbsolutePath().getParent(), securityHome,
                    java.time.Instant.now());
            if (!broken.isEmpty()) {
                throw new BuildException("a dependency does not match the key that nabu.lock pins for it:\n  " + String.join("\n  ", broken)
                        + "\nDo not use the file until you know why; see nabu security signatures --verify.");
            }
            for (final String pin : io.github.potjerodekool.nabu.security.gate.BuildGate.pinWarnings(projectFile.toAbsolutePath().getParent(), securityHome)) {
                warnings.add("security: " + pin);
            }
            return false;
        }
        final var gate = result.judgement().gate();
        if (result.blocks()) {
            throw blocked(result);
        }
        for (final String reason : gate.reasons()) {
            warnings.add("security: " + gate.outcome() + ": " + reason);
        }
        return result.policy().buildFull();
    }

    /** What pass 1 found for a module: its locked artifacts, their files, its annotation processors and its compiler plugins. */
    private record Resolved(List<LockFile.Artifact> artifacts, Map<String, Path> files, List<ClasspathEntry> processors, List<Path> antlrTool,
                            List<ClasspathEntry> plugins) {
    }

    /** The line of the lock for a plugin of the marketplace, asking the marketplace when there is none (or with --update). */
    private LockFile.LockedPlugin marketplacePlugin(final Module module, final PluginDeclaration plugin, final Options options, final LockBox box,
                                                    final Set<String> warnings) {
        final LockFile.LockedPlugin locked = box.lock.plugin(plugin.key(), plugin.version());
        if (locked != null && !options.update()) {
            return locked;
        }
        if (options.locked() || options.offline()) {
            if (locked != null && options.offline()) {
                return locked;
            }
            throw new BuildException(module.name() + ": the plugin " + plugin.key() + " " + plugin.version() + " is not in " + LockFile.NAME
                    + ", and " + (options.locked() ? "--locked" : "--offline") + " does not allow asking the marketplace");
        }
        final List<String> notices = new ArrayList<>();
        box.lock = new MarketplaceLock(marketplace(), securityHome).record(box.lock, plugin.key(), plugin.version(), null, notices);
        warnings.addAll(notices);
        box.lock.write(box.path);
        box.written = true;
        return box.lock.plugin(plugin.key(), plugin.version());
    }

    private Marketplace marketplace() {
        return Marketplace.of(securityHome.resolve("settings.toml"), securityEnvironment, transport);
    }

    /** The suffix of the group of {@code nabu.lock} with the compiler plugins of a module. */
    static final String PLUGINS = ":plugins";

    /**
     * Fails the build unless every artifact of the compiler plugins is {@code VERIFIED} (signed by a key that {@code nabu.lock} or the policy pins for its group) or
     * {@code EXCEPTED} (a signature exception of the policy).
     */
    private void pluginSignatures(final Path projectFile, final Set<String> groups) {
        if (groups.isEmpty()) {
            return;
        }
        final List<io.github.potjerodekool.nabu.security.supply.SignatureCheck.Entry> entries;
        try {
            entries = io.github.potjerodekool.nabu.security.gate.SignatureGate.required(projectFile.toAbsolutePath().getParent(), cacheRoot, securityHome,
                    securityEnvironment, groups, java.time.Instant.now());
        } catch (final RuntimeException e) {
            throw new BuildException("the signatures of the compiler plugins cannot be checked: " + e.getMessage(), e);
        }
        final List<String> problems = entries.stream()
                .filter(e -> e.state() != io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.VERIFIED
                        && e.state() != io.github.potjerodekool.nabu.security.supply.SignatureCheck.State.EXCEPTED)
                .map(e -> e.purl() + ": " + e.state() + ": " + e.detail())
                .toList();
        if (!problems.isEmpty()) {
            throw new BuildException("a compiler plugin runs inside the compiler, so it and every library of it must be signed by a key that nabu.lock pins for its group:\n  "
                    + String.join("\n  ", problems)
                    + "\nWhich key signed what: nabu security deps keys suggest. To trust a key: nabu security deps keys fetch <fingerprint>, then "
                    + "nabu security deps keys pin <group> <fingerprint> --accept <fingerprint>. Without a signature only a signature exception of the policy lets it through.");
        }
    }

    /** What compiling a module gave: the outcome and the class path it was compiled with. */
    private record Compiled(ModuleOutcome outcome, List<ClasspathEntry> classpath) {
    }

    private Map<String, Compiled> compileAll(final List<Module> order, final Map<String, Resolved> resolvedOf, final Options options,
                                             final Map<String, Built> built, final Map<String, Map<String, Path>> runtimeOf) {
        final Map<String, Compiled> result = new LinkedHashMap<>();
        final int jobs = Math.min(options.effectiveJobs(), order.size());
        if (jobs <= 1) {
            for (final Module module : order) {
                result.put(module.name(), compile(module, resolvedOf.get(module.name()), options, built, runtimeOf));
            }
            return result;
        }
        final java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(jobs, runnable -> {
            final Thread thread = new Thread(runnable, "nabu-build");
            thread.setDaemon(true);
            return thread;
        });
        try {
            // the order is topological: the futures of the modules that a module depends on are there before it
            final Map<String, java.util.concurrent.CompletableFuture<Compiled>> futures = new LinkedHashMap<>();
            for (final Module module : order) {
                final var dependencies = module.moduleDependencies().stream().map(futures::get)
                        .toArray(java.util.concurrent.CompletableFuture[]::new);
                futures.put(module.name(), java.util.concurrent.CompletableFuture.allOf(dependencies).thenApplyAsync(ignored -> {
                    if (failed.get()) {
                        throw new java.util.concurrent.CancellationException("another module failed");
                    }
                    try {
                        return compile(module, resolvedOf.get(module.name()), options, built, runtimeOf);
                    } catch (final RuntimeException | Error e) {
                        failed.set(true);
                        throw e;
                    }
                }, pool));
            }
            Throwable first = null;
            for (final var entry : futures.entrySet()) {
                try {
                    result.put(entry.getKey(), entry.getValue().join());
                } catch (final java.util.concurrent.CompletionException | java.util.concurrent.CancellationException e) {
                    final Throwable cause = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
                    // the failure that started it, not the modules that were skipped because of it
                    if (first == null || (first instanceof java.util.concurrent.CancellationException
                            && !(cause instanceof java.util.concurrent.CancellationException))) {
                        first = cause;
                    }
                }
            }
            if (first != null) {
                if (first instanceof RuntimeException r) {
                    throw r;
                }
                if (first instanceof Error r) {
                    throw r;
                }
                throw new BuildException(String.valueOf(first.getMessage()), first);
            }
            return result;
        } finally {
            pool.shutdown();
        }
    }

    /** Steps 2 and 3 for one module: its class path, then building it or finding that nothing changed. */
    private Compiled compile(final Module module, final Resolved resolved, final Options options, final Map<String, Built> built,
                             final Map<String, Map<String, Path>> runtimeOf) {
        final List<LockFile.Artifact> artifacts = resolved.artifacts();
        final Map<String, Path> files = resolved.files();
        final List<ClasspathEntry> processors = resolved.processors();
        final List<ClasspathEntry> plugins = resolved.plugins();

            // 2. the class path: its own dependencies, then the modules it depends on and what those offer
            final Map<String, ClasspathEntry> classpath = new LinkedHashMap<>();
            final Map<String, ClasspathEntry> exports = new LinkedHashMap<>();
            for (final LockFile.Artifact a : artifacts) {
                final ClasspathEntry entry = new ClasspathEntry(key(a.coordinates()), files.get(a.coordinates().toString()), a.sha256());
                if (a.scope().equals("compile") || a.scope().equals("provided")) {
                    classpath.putIfAbsent(entry.key(), entry);
                }
            }
            for (final String dependency : module.moduleDependencies()) {
                final Built other = built.get(dependency);
                if (other == null) {
                    throw new BuildException("module " + module.name() + " depends on " + dependency + ", which was not built");
                }
                for (final ClasspathEntry e : other.exports()) {
                    classpath.putIfAbsent(e.key(), e);
                }
            }
            // what the module offers to others: itself, then its own compile dependencies, then what its modules offer
            final List<ClasspathEntry> offered = new ArrayList<>();
            for (final LockFile.Artifact a : artifacts) {
                if (a.scope().equals("compile")) {
                    offered.add(new ClasspathEntry(key(a.coordinates()), files.get(a.coordinates().toString()), a.sha256()));
                }
            }
            for (final String dependency : module.moduleDependencies()) {
                if (!module.providedModuleDependencies().contains(dependency)) {
                    offered.addAll(built.get(dependency).exports());
                }
            }

            // 3. build, or find that nothing changed
            final int release = options.release() != null ? options.release()
                    : module.jdk() != null ? module.jdk().minimalVersion() : Runtime.version().feature();
            final Path jar = module.directory().resolve("target").resolve("nabu").resolve(module.name() + "-" + module.version() + ".jar")
                    .toAbsolutePath().normalize();
            final Path state = jar.resolveSibling(".state");
            final String fingerprint = fingerprint(module, classpath.values(), processors, plugins, release);

            final ModuleOutcome outcome;
            if (Files.isRegularFile(jar) && fingerprint.equals(readState(state))) {
                outcome = new ModuleOutcome(module.name(), Status.UP_TO_DATE, jar, List.of());
            } else {
                deleteQuietly(state);
                final List<Path> generated = module.antlr() == null ? List.of() : List.of(AntlrGenerator.generate(module, resolved.antlrTool()));
                final ModuleBuilder.Result result = new ModuleBuilder().build(module,
                        classpath.values().stream().map(ClasspathEntry::file).toList(),
                        new ModuleBuilder.Options(release, processors.stream().map(ClasspathEntry::file).toList(), generated,
                                plugins.stream().map(ClasspathEntry::file).toList()));
                writeState(state, fingerprint);
                outcome = new ModuleOutcome(module.name(), Status.BUILT, result.jar(), result.messages());
            }

            final List<ClasspathEntry> exported = new ArrayList<>();
            exported.add(new ClasspathEntry("module:" + module.name(), outcome.jar(), sha256(outcome.jar())));
            exported.addAll(offered);
            for (final ClasspathEntry e : exported) {
                exports.putIfAbsent(e.key(), e);
            }
            built.put(module.name(), new Built(outcome.jar(), exported.get(0).sha256(), List.copyOf(exports.values())));

            // what running the module needs: its jar, its compile and runtime dependencies, then the same of the modules it depends on
            final Map<String, Path> run = new LinkedHashMap<>();
            run.put("module:" + module.name(), outcome.jar());
            for (final LockFile.Artifact a : artifacts) {
                if (a.scope().equals("compile") || a.scope().equals("runtime")) {
                    run.putIfAbsent(key(a.coordinates()), files.get(a.coordinates().toString()));
                }
            }
            for (final String dependency : module.moduleDependencies()) {
                if (module.providedModuleDependencies().contains(dependency)) {
                    continue;
                }
                for (final Map.Entry<String, Path> e : runtimeOf.get(dependency).entrySet()) {
                    run.putIfAbsent(e.getKey(), e.getValue());
                }
            }
            runtimeOf.put(module.name(), run);

        return new Compiled(outcome, List.copyOf(classpath.values()));
    }

    private static final class LockBox {
        LockFile lock;
        boolean written;
        final Path path;

        LockBox(final LockFile lock, final boolean written, final Path path) {
            this.lock = lock;
            this.written = written;
            this.path = path;
        }
    }

    /**
     * Compiles the tests of the module and runs them on the JUnit Platform. The test class path is the jar of the module, its
     * dependencies of every scope (test too) and what the modules it depends on offer; the console launcher of JUnit, in the version of the
     * JUnit Platform that the module uses, comes after it and is in the lock too.
     */
    private TestOutcome runTests(final Module module, final Project project, final Options options, final ArtifactFetcher fetcher,
                                 final List<Repository> repositories, final LockBox box, final List<LockFile.Artifact> artifacts,
                                 final Map<String, Path> files, final Path jar, final Iterable<ClasspathEntry> mainClasspath,
                                 final Map<String, Path> testModules,
                                 final List<ClasspathEntry> processors, final List<ClasspathEntry> plugins, final Set<String> warnings) {
        final Map<String, Path> testPath = new LinkedHashMap<>();
        testPath.put("module:" + module.name(), jar);
        for (final LockFile.Artifact a : artifacts) {
            testPath.putIfAbsent(key(a.coordinates()), files.get(a.coordinates().toString()));
        }
        for (final ClasspathEntry e : mainClasspath) {
            testPath.putIfAbsent(e.key(), e.file());
        }
        testModules.forEach(testPath::putIfAbsent);
        final int release = options.release() != null ? options.release()
                : module.jdk() != null ? module.jdk().minimalVersion() : Runtime.version().feature();
        final ModuleBuilder.Result compiled = new ModuleBuilder().buildTests(module, List.copyOf(testPath.values()), new ModuleBuilder.Options(release,
                processors.stream().map(ClasspathEntry::file).toList(), List.of(), plugins.stream().map(ClasspathEntry::file).toList()));
        if (compiled == null) {
            return new TestOutcome(module.name(), "none");
        }
        compiled.messages().forEach(m -> warnings.add(module.name() + " (tests): " + m));

        final String platform = platformVersion(artifacts);
        if (platform == null) {
            throw new BuildException(module.name() + " has tests, but no JUnit on its class path: add a dependency such as "
                    + "\"org.junit.jupiter:junit-jupiter\" = { version = \"...\", scope = \"test\" } to its module.toml");
        }
        for (final LockFile.Artifact a : consoleArtifacts(module, options, fetcher, repositories, box, files, platform)) {
            testPath.putIfAbsent(key(a.coordinates()), files.get(a.coordinates().toString()));
        }
        final int code = TestRunner.run(module, List.copyOf(testPath.values()), compiled.classes(), testOutput, options.selection());
        if (code != 0 && code != 1) {
            throw new BuildException(module.name() + ": the test launcher ended with exit code " + code + " (no tests found, or it failed)");
        }
        return new TestOutcome(module.name(), code == 0 ? "passed" : "failed");
    }

    /** The version of the JUnit Platform that the artifacts have, or null if they have none. */
    private static String platformVersion(final List<LockFile.Artifact> artifacts) {
        for (final LockFile.Artifact a : artifacts) {
            final MavenCoordinates c = a.coordinates();
            if (c.groupId().equals("org.junit.platform") && (c.artifactId().equals("junit-platform-engine")
                    || c.artifactId().equals("junit-platform-commons") || c.artifactId().equals("junit-platform-launcher"))) {
                return c.version();
            }
        }
        return null;
    }

    /** The console launcher of the JUnit Platform {@code version}, from the lock or resolved and written to it. */
    private List<LockFile.Artifact> consoleArtifacts(final Module module, final Options options, final ArtifactFetcher fetcher,
                                                     final List<Repository> repositories, final LockBox box,
                                                     final Map<String, Path> files, final String version) {
        final String name = module.name() + ":junit-console";
        final StringBuilder text = new StringBuilder("junit-platform-console " + version + "\n");
        repositories.forEach(r -> text.append("repository ").append(r.name()).append(' ').append(r.url()).append('\n'));
        final String declared = sha256(text.toString().getBytes(StandardCharsets.UTF_8));

        return lockedGroup(module, name, declared,
                List.of(new DependencyResolver.Root("org.junit.platform", "junit-platform-console", version, "compile")),
                DependencyResolver.Management.NONE, "the test launcher", options, fetcher, repositories, box, files);
    }

    /**
     * An extra group of artifacts of a module (its annotation processors, the test launcher) that has its own entry in the lock: taken from
     * the lock (every file checked against its hash) or resolved and written to it.
     */
    private List<LockFile.Artifact> lockedGroup(final Module module, final String name, final String declared,
                                                final List<DependencyResolver.Root> roots, final DependencyResolver.Management management,
                                                final String what, final Options options, final ArtifactFetcher fetcher,
                                                final List<Repository> repositories, final LockBox box, final Map<String, Path> files) {
        final LockFile.ModuleLock locked = box.lock.module(name);
        if (locked != null && !options.update()) {
            if (!locked.declared().equals(declared)) {
                throw new BuildException(LockFile.NAME + " is out of date for " + what + " of module " + module.name()
                        + " (what they ask for is not what it was). Run the build with --update.");
            }
            for (final LockFile.Artifact a : locked.artifacts()) {
                final ArtifactFetcher.Fetched fetched = fetch(fetcher, a.coordinates(), repositories, module);
                if (!fetched.sha256().equals(a.sha256())) {
                    throw new BuildException(module.name() + ": " + a.coordinates() + " is not the file the lock has: the lock says sha256 "
                            + a.sha256() + ", " + fetched.repository() + " gave " + fetched.sha256() + ". Run the build with --update if it was republished.");
                }
                files.put(a.coordinates().toString(), fetched.file());
            }
            return locked.artifacts();
        }
        if (options.locked()) {
            throw new BuildException(module.name() + ": " + (options.update() ? "--update" : LockFile.NAME + " has no entry for " + what)
                    + " would resolve and write the lock, which --locked does not allow");
        }
        final DependencyResolver.Resolution resolution;
        try {
            resolution = new DependencyResolver(fetcher, repositories).resolve(roots, management);
        } catch (final ResolveException e) {
            throw new BuildException(module.name() + ": " + what + ": " + e.getMessage(), e);
        }
        final List<LockFile.Artifact> result = new ArrayList<>();
        for (final DependencyResolver.Resolved r : resolution.artifacts()) {
            if (r.file() != null) {
                result.add(new LockFile.Artifact(r.coordinates(), r.scope(), r.sha256(), r.by(), r.licenses(), r.supplier()));
                files.put(r.coordinates().toString(), r.file());
            }
        }
        box.lock = box.lock.with(new LockFile.ModuleLock(name, declared, List.copyOf(result)));
        box.lock.write(box.path);
        box.written = true;
        return result;
    }

    /**
     * What the modules resolve to (always resolved, never from the lock, and nothing is written): their own dependencies as a list in
     * class path order, each with the way it was reached.
     *
     * @param only the module to report, empty: all
     */
    public List<ModuleDependencies> dependencies(final Path projectFile, final List<String> only, final Options options) {
        final Project project;
        try {
            project = Parser.parseProject(projectFile);
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        final List<String> problems = Checks.check(project, Runtime.version().feature());
        if (!problems.isEmpty()) {
            throw new BuildException(projectFile + ":\n  " + String.join("\n  ", problems));
        }
        final List<Module> modules = only.isEmpty() ? Checks.order(project)
                : select(Checks.order(project), only).stream().filter(m -> only.contains(m.name())).toList();
        final ArtifactFetcher fetcher = new ArtifactFetcher(cacheRoot, transport, new ArtifactFetcher.Options(options.offline(), false));
        final List<ModuleDependencies> result = new ArrayList<>();
        for (final Module module : modules) {
            final List<DependencyResolver.Root> roots = roots(module);
            try {
                final DependencyResolver.Resolution resolution = new DependencyResolver(fetcher, repositories(module, project)).resolve(roots, management(module, project));
                result.add(new ModuleDependencies(module.name(), module.moduleDependencies(), resolution.artifacts(), resolution.warnings()));
            } catch (final ResolveException e) {
                throw new BuildException(module.name() + ": " + e.getMessage(), e);
            }
        }
        return result;
    }

    private static ArtifactFetcher.Fetched fetch(final ArtifactFetcher fetcher, final MavenCoordinates coordinates,
                                                 final List<Repository> repositories, final Module module) {
        try {
            return fetcher.fetch(coordinates, repositories);
        } catch (final ResolveException e) {
            throw new BuildException(module.name() + ": " + e.getMessage(), e);
        }
    }

    /** The modules to build: those asked for and what they need, in build order. */
    private static List<Module> select(final List<Module> order, final List<String> only) {
        if (only.isEmpty()) {
            return order;
        }
        final Map<String, Module> byName = new LinkedHashMap<>();
        order.forEach(m -> byName.put(m.name(), m));
        final Set<String> wanted = new LinkedHashSet<>();
        for (final String name : only) {
            if (!byName.containsKey(name)) {
                throw new BuildException("there is no module " + name + " in the workspace (modules: " + byName.keySet() + ")");
            }
            addWithDependencies(byName.get(name), byName, wanted);
        }
        return order.stream().filter(m -> wanted.contains(m.name())).toList();
    }

    private static void addWithDependencies(final Module module, final Map<String, Module> byName, final Set<String> wanted) {
        if (wanted.add(module.name())) {
            module.moduleDependencies().forEach(d -> addWithDependencies(byName.get(d), byName, wanted));
            module.testModuleDependencies().forEach(d -> addWithDependencies(byName.get(d), byName, wanted));
        }
    }

    private static List<DependencyResolver.Root> roots(final Module module) {
        return module.dependencies().stream()
                .map(d -> new DependencyResolver.Root(d.groupId(), d.artifactId(), d.version(), d.scope(), List.of(), classifier(d.classifier())))
                .toList();
    }

    /** {@code ${platform}} in a classifier is the platform of this machine, as the native libraries of JavaCPP are named. */
    static String classifier(final String classifier) {
        if (classifier == null || !classifier.contains("${platform}")) {
            return classifier;
        }
        final String os = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT);
        final String arch = System.getProperty("os.arch").toLowerCase(java.util.Locale.ROOT);
        return classifier.replace("${platform}", (os.startsWith("windows") ? "windows" : os.startsWith("mac") ? "macosx" : "linux")
                + "-" + (arch.equals("aarch64") || arch.equals("arm64") ? "arm64" : "x86_64"));
    }

    /** The dependency management of the module, then that of the project (an entry or a BOM that both have is the module's). */
    static DependencyResolver.Management management(final Module module, final Project project) {
        final List<String> imports = new ArrayList<>(module.dependencyManagement().imports());
        project.dependencyManagement().imports().stream().filter(i -> !imports.contains(i)).forEach(imports::add);
        final Map<String, DependencyResolver.Managed> entries = new LinkedHashMap<>();
        for (final var source : List.of(module.dependencyManagement(), project.dependencyManagement())) {
            for (final var d : source.dependencies()) {
                entries.putIfAbsent(d.groupId() + ":" + d.artifactId(), new DependencyResolver.Managed(d.version(), d.scope()));
            }
        }
        return new DependencyResolver.Management(List.copyOf(imports), entries);
    }

    /** The repositories of the module, then those of the project (a name that both have is the module's). */
    private static List<Repository> repositories(final Module module, final Project project) {
        final Map<String, Repository> result = new LinkedHashMap<>();
        module.repositories().forEach(r -> result.putIfAbsent(r.name(), r));
        project.repositories().forEach(r -> result.putIfAbsent(r.name(), r));
        return List.copyOf(result.values());
    }

    private static String key(final MavenCoordinates c) {
        return c.groupId() + ":" + c.artifactId() + ":" + c.extension() + ":" + (c.classifier() == null ? "" : c.classifier());
    }

    /** What the module asks of the repositories: the dependencies that are resolved, and where they are looked for. */
    private static String declared(final Module module, final Project project, final List<Repository> repositories) {
        final StringBuilder sb = new StringBuilder();
        final DependencyResolver.Management management = management(module, project);
        management.imports().forEach(i -> sb.append("import ").append(i).append('\n'));
        management.dependencies().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                .forEach(e -> sb.append("manage ").append(e.getKey()).append(' ').append(e.getValue().version()).append(' ')
                        .append(e.getValue().scope()).append('\n'));
        module.dependencies()
                .forEach(d -> sb.append("dependency ").append(d.groupId()).append(':').append(d.artifactId()).append(':').append(d.version())
                        .append(':').append(d.scope()).append(d.classifier() == null ? "" : ":" + classifier(d.classifier())).append('\n'));
        repositories.forEach(r -> sb.append("repository ").append(r.name()).append(' ').append(r.url()).append('\n'));
        return sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** A hash of everything the build of the module depends on. */
    private static String fingerprint(final Module module, final Iterable<ClasspathEntry> classpath, final Iterable<ClasspathEntry> processors,
                                      final Iterable<ClasspathEntry> plugins, final int release) {
        final MessageDigest digest = digest();
        add(digest, STATE_VERSION);
        add(digest, "java " + Runtime.version().feature() + " release " + release);
        try {
            add(digest, "module.toml " + sha256(module.directory().resolve("module.toml")));
            final List<String> grammars = module.antlr() == null ? List.of() : module.antlr().sources();
            for (final List<String> directories : List.of(module.sources(), module.resources(), grammars)) {
                add(digest, "--");
                for (final String directory : directories) {
                    final Path root = module.directory().resolve(directory).toAbsolutePath().normalize();
                    if (Files.isDirectory(root)) {
                        try (Stream<Path> walk = Files.walk(root)) {
                            for (final Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                                add(digest, directory + "/" + root.relativize(file).toString().replace('\\', '/') + " " + sha256(file));
                            }
                        }
                    }
                }
            }
            for (final var set : module.copies()) {
                final Path from = module.directory().resolve(set.from()).toAbsolutePath().normalize();
                for (final Path file : ModuleBuilder.copied(module, set)) {
                    add(digest, set.into() + "/" + from.relativize(file).toString().replace('\\', '/') + " " + sha256(file));
                }
            }
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot read the sources: " + e.getMessage(), e);
        }
        add(digest, "--");
        for (final ClasspathEntry e : classpath) {
            add(digest, e.key() + " " + e.sha256());
        }
        add(digest, "-- processors");
        for (final ClasspathEntry e : processors) {
            add(digest, e.key() + " " + e.sha256());
        }
        // only with plugins, so that the state of a module without plugins stays what it was (no rebuild)
        if (plugins.iterator().hasNext()) {
            add(digest, "-- plugins");
            for (final ClasspathEntry e : plugins) {
                add(digest, e.key() + " " + e.sha256());
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void add(final MessageDigest digest, final String text) {
        digest.update(text.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private static String readState(final Path state) {
        try {
            return Files.isRegularFile(state) ? Files.readString(state, StandardCharsets.US_ASCII).strip() : null;
        } catch (final IOException e) {
            return null;
        }
    }

    private static void writeState(final Path state, final String fingerprint) {
        try {
            Files.writeString(state, fingerprint, StandardCharsets.US_ASCII);
        } catch (final IOException e) {
            throw new BuildException("cannot write " + state + ": " + e.getMessage(), e);
        }
    }

    private static void deleteQuietly(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (final IOException e) {
            // a state file that stays is harmless: the build that follows writes it again
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(final byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    private static String sha256(final Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            final MessageDigest digest = digest();
            final byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final IOException e) {
            throw new BuildException("cannot read " + file + ": " + e.getMessage(), e);
        }
    }
}
