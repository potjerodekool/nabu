package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.ArtifactFetcher;
import io.github.potjerodekool.nabu.build.resolve.RepositoryCredentials;
import io.github.potjerodekool.nabu.build.resolve.ResolveException;
import io.github.potjerodekool.nabu.build.resolve.Transport;
import io.github.potjerodekool.tools.Checks;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.ProjectException;
import io.github.potjerodekool.tools.model.Module;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The commands {@code nabu build}, {@code clean}, {@code deps} and {@code check}. The {@code nabu} command calls {@link #run} by
 * reflection, as it does for the native backend; the first argument is the name of the command. The exit code is 0 for success, 1 when
 * the build or the project fails, 2 for a command line that is not understood.
 */
public final class BuildCommand {

    private static final String USAGE = """
            Usage:
              nabu build [module...] [options]   build the modules of the workspace (all, or those named and what they need)
              nabu test [module...] [options]    build the modules, then compile and run their tests (JUnit Platform; all modules, or those named)
              nabu run [module] [options] [-- args]   build the module, then run its main class (module.main) with the class path of its jar and dependencies
              nabu native [module] [options] [-- args]   build the module, then compile it to an executable with the native backend (args go to nabu native-image)
              nabu reproduce [module...] [options]   build twice from a clean state and compare the jars: says per module if the same inputs gave the same bytes
                                         (--native: also make the native executable of the main module twice and compare it)
              nabu clean [options]               remove target/nabu of every module (not nabu.lock)
              nabu deps [module] [options]       show the dependencies a module resolves to, as a tree
              nabu check [options]               read project.toml and the module.toml files and report what is wrong, without building
              nabu plugins <command>             find plugins in the marketplace and add, update or remove them (nabu plugins --help)

            Options:
              --project, -p <file>   the workspace file (default: project.toml in the current directory)
              --offline              use the local repository (~/.nabu/repository) only
              --update               resolve again and write nabu.lock, also for modules that it has
              -j, --jobs <n>         compile n modules at the same time (default: the number of processors, at most 4)
              --tests <pattern>      (nabu test) only these test classes: Name, pkg.Name, a pattern with *, or Class#method; repeatable
              --tag <expr>           (nabu test) only tests with this JUnit tag; repeatable
              --exclude-tag <expr>   (nabu test) not the tests with this JUnit tag; repeatable
              --locked               use nabu.lock as it is: fail instead of resolving or writing it (for a build on a server)
              --release <n>          compile for Java n (default: the java.min of the module)
            """;

    private final Path workingDirectory;
    private final Transport transport;
    private final Path cacheRoot;
    private final PrintStream out;
    private final PrintStream err;
    private final NativeLauncher inProcess = BuildCommand::reflectNative;
    private NativeLauncher nativeLauncher = inProcess;

    BuildCommand(final Path workingDirectory, final Path cacheRoot, final Transport transport, final PrintStream out, final PrintStream err) {
        this.workingDirectory = workingDirectory.toAbsolutePath().normalize();
        this.cacheRoot = cacheRoot;
        this.transport = transport;
        this.out = out;
        this.err = err;
    }

    private Path securityHome;
    private java.util.Map<String, String> securityEnvironment;
    private Path securityData;

    /** For tests: where the security policy of the user and the vulnerability data are looked for. */
    BuildCommand withSecurity(final Path nabuHome, final java.util.Map<String, String> environment, final Path data) {
        this.securityHome = nabuHome;
        this.securityEnvironment = environment;
        this.securityData = data;
        return this;
    }

    BuildCommand withNativeLauncher(final NativeLauncher launcher) {
        this.nativeLauncher = launcher;
        return this;
    }

    /** The front door for the {@code nabu} command. */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err) {
        final RepositoryCredentials credentials;
        try {
            credentials = RepositoryCredentials.ofUser();
        } catch (final ResolveException e) {
            err.println("nabu: " + e.getMessage());
            return 1;
        }
        credentials.warnings().forEach(warning -> err.println("nabu: warning: " + warning));
        return new BuildCommand(Path.of(System.getProperty("user.dir")), ArtifactFetcher.defaultCache(), new Transport.Default(credentials), out, err)
                .execute(args);
    }

    private record Parsed(String command, List<String> names, Path project, boolean offline, boolean update, boolean locked, Integer release,
                          int jobs, TestSelection selection, List<String> programArguments, boolean alsoNative) {
    }

    int execute(final List<String> args) {
        if (!args.isEmpty() && args.getFirst().equals("plugins")) {
            return plugins(args.subList(1, args.size()));
        }
        final Parsed parsed;
        try {
            parsed = parse(args);
        } catch (final IllegalArgumentException e) {
            err.println("nabu: " + e.getMessage());
            err.println();
            err.print(USAGE);
            return 2;
        }
        if (parsed == null) {
            out.print(USAGE);
            return 0;
        }
        try {
            return switch (parsed.command()) {
                case "build" -> build(parsed, false);
                case "test" -> build(parsed, true);
                case "run" -> run(parsed);
                case "native" -> nativeImage(parsed);
                case "reproduce" -> reproduce(parsed);
                case "clean" -> clean(parsed);
                case "deps" -> deps(parsed);
                case "check" -> check(parsed);
                default -> throw new IllegalStateException(parsed.command());
            };
        } catch (final BuildException e) {
            err.println("nabu " + parsed.command() + ": " + e.getMessage());
            return 1;
        }
    }

    private int plugins(final List<String> args) {
        final Path home = securityHome != null ? securityHome : Path.of(System.getProperty("user.home"), ".nabu");
        final java.util.Map<String, String> environment = securityEnvironment != null ? securityEnvironment : System.getenv();
        try {
            return new PluginsCommand(workingDirectory, home, environment, transport, out).execute(args);
        } catch (final IllegalArgumentException e) {
            err.println("nabu: " + e.getMessage());
            err.println();
            err.print(PluginsCommand.USAGE);
            return 2;
        } catch (final BuildException e) {
            err.println("nabu plugins: " + e.getMessage());
            return 1;
        }
    }

    private Parsed parse(final List<String> args) {
        if (args.isEmpty() || args.get(0).equals("-h") || args.get(0).equals("--help")) {
            return null;
        }
        final String command = args.get(0);
        if (!List.of("build", "test", "run", "native", "clean", "deps", "check", "reproduce").contains(command)) {
            throw new IllegalArgumentException("unknown command: " + command);
        }
        final List<String> names = new ArrayList<>();
        Path project = null;
        boolean offline = false;
        boolean update = false;
        boolean locked = false;
        Integer release = null;
        int jobs = 0;
        boolean alsoNative = false;
        final List<String> tests = new ArrayList<>();
        final List<String> includeTags = new ArrayList<>();
        final List<String> excludeTags = new ArrayList<>();
        final List<String> programArguments = new ArrayList<>();
        for (int i = 1; i < args.size(); i++) {
            final String a = args.get(i);
            if (a.equals("--") && (command.equals("run") || command.equals("native"))) {
                programArguments.addAll(args.subList(i + 1, args.size()));
                break;
            }
            switch (a) {
                case "-h", "--help" -> {
                    return null;
                }
                case "--offline" -> offline = true;
                case "--update" -> update = true;
                case "--native" -> {
                    if (!command.equals("reproduce")) {
                        throw new IllegalArgumentException(a + " is for nabu reproduce");
                    }
                    alsoNative = true;
                }
                case "--locked" -> locked = true;
                case "--project", "-p" -> {
                    if (++i >= args.size()) {
                        throw new IllegalArgumentException(a + " needs a file");
                    }
                    project = workingDirectory.resolve(args.get(i));
                }
                case "--tests", "--tag", "--exclude-tag" -> {
                    if (!command.equals("test")) {
                        throw new IllegalArgumentException(a + " is for nabu test");
                    }
                    if (++i >= args.size()) {
                        throw new IllegalArgumentException(a + " needs a value");
                    }
                    (a.equals("--tests") ? tests : a.equals("--tag") ? includeTags : excludeTags).add(args.get(i));
                }
                case "--jobs", "-j" -> {
                    if (++i >= args.size()) {
                        throw new IllegalArgumentException(a + " needs a number");
                    }
                    try {
                        jobs = Integer.parseInt(args.get(i));
                    } catch (final NumberFormatException e) {
                        throw new IllegalArgumentException(a + " needs a number, not " + args.get(i));
                    }
                    if (jobs < 1) {
                        throw new IllegalArgumentException(a + " needs a number of 1 or more");
                    }
                }
                case "--release" -> {
                    if (++i >= args.size()) {
                        throw new IllegalArgumentException("--release needs a number");
                    }
                    try {
                        release = Integer.parseInt(args.get(i));
                    } catch (final NumberFormatException e) {
                        throw new IllegalArgumentException("--release needs a number, not " + args.get(i));
                    }
                }
                default -> {
                    if (a.startsWith("-")) {
                        throw new IllegalArgumentException("unknown option: " + a);
                    }
                    names.add(a);
                }
            }
        }
        if (!command.equals("build") && !command.equals("test") && !command.equals("run") && !command.equals("native") && !command.equals("deps") && !command.equals("reproduce") && !names.isEmpty()) {
            throw new IllegalArgumentException(command + " takes no module names (" + names + ")");
        }
        if ((command.equals("deps") || command.equals("run") || command.equals("native")) && names.size() > 1) {
            throw new IllegalArgumentException(command + " takes one module name at most");
        }
        if (locked && update) {
            throw new IllegalArgumentException("--locked and --update cannot be combined");
        }
        return new Parsed(command, names, project != null ? project : workingDirectory.resolve("project.toml"), offline, update, locked, release, jobs, new TestSelection(tests, includeTags, excludeTags), programArguments, alsoNative);
    }

    private Path projectFile(final Parsed parsed) {
        if (!Files.isRegularFile(parsed.project())) {
            throw new BuildException(parsed.project() + " does not exist (run nabu in the directory with project.toml, or use --project <file>)");
        }
        return parsed.project();
    }

    private WorkspaceBuilder builder() {
        final var builder = new WorkspaceBuilder(cacheRoot, transport, out);
        return securityHome == null ? builder : builder.withSecurity(securityHome, securityEnvironment, securityData);
    }

    private int build(final Parsed parsed, final boolean test) {
        final long start = System.nanoTime();
        final WorkspaceBuilder.Options options = new WorkspaceBuilder.Options(parsed.offline(), parsed.update(), parsed.locked(), parsed.release()).withJobs(parsed.jobs()).withSelection(parsed.selection());
        final WorkspaceBuilder.Outcome outcome = builder().build(projectFile(parsed), parsed.names(), test ? options.withTest() : options);
        int built = 0;
        final int width = outcome.modules().stream().mapToInt(m -> m.module().length()).max().orElse(0);
        for (final WorkspaceBuilder.ModuleOutcome m : outcome.modules()) {
            if (m.status() == WorkspaceBuilder.Status.BUILT) {
                built++;
            }
            out.println(pad(m.module(), width) + "  " + (m.status() == WorkspaceBuilder.Status.BUILT ? "built       " : "up to date  ") + shown(m.jar()));
            m.messages().forEach(message -> out.println("    " + message));
        }
        outcome.warnings().forEach(w -> out.println("warning: " + w));
        if (outcome.lockWritten()) {
            out.println("wrote " + LockFile.NAME);
        }
        final int modules = outcome.modules().size();
        out.println(modules + (modules == 1 ? " module: " : " modules: ") + built + " built, " + (modules - built) + " up to date ("
                + String.format(java.util.Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e9) + " s)");
        if (test) {
            outcome.tests().forEach(t -> out.println("tests " + pad(t.module(), width) + "  " + (t.result().equals("none") ? "no test sources" : t.result())));
            if (outcome.testsFailed()) {
                err.println("nabu test: tests failed");
                return 1;
            }
        }
        return 0;
    }

    /** Builds the module, then starts a JVM of the JDK that runs the build with its main class; the exit code is that of the program. */
    private int run(final Parsed parsed) {
        final Path projectFile = projectFile(parsed);
        final Module module = mainModule(parsed, projectFile);
        final WorkspaceBuilder.Outcome outcome = buildForRun(parsed, projectFile, module);
        return Launcher.run(module, outcome.runPaths().get(module.name()), parsed.programArguments(), out);
    }

    /** Builds the module, then hands its class path and main class to the native backend; the arguments after {@code --} are its options. */
    private int nativeImage(final Parsed parsed) {
        final Path projectFile = projectFile(parsed);
        final Module module = mainModule(parsed, projectFile);
        final WorkspaceBuilder.Outcome outcome = buildForRun(parsed, projectFile, module);
        final Path directory = module.directory().resolve("target").resolve("nabu").resolve("native");
        final var settings = module.nativeSettings();
        final List<Path> classPath = new ArrayList<>();
        if (settings.aot() != null) {
            final int release = parsed.release() != null ? parsed.release()
                    : module.jdk() != null ? module.jdk().minimalVersion() : Runtime.version().feature();
            classPath.addAll(SpringAot.run(module, outcome.runPaths().get(module.name()), release, out));
        }
        classPath.addAll(ServiceRemover.apply(module, outcome.runPaths().get(module.name()), settings.removeServices(), directory.resolve("patched")));
        final List<String> arguments = new ArrayList<>();
        arguments.add("--class-path");
        arguments.add(classPath.stream().map(p -> p.toAbsolutePath().toString()).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator)));
        arguments.add("-o");
        arguments.add(module.name());
        arguments.add("-d");
        arguments.add(directory.toString());
        arguments.addAll(settings.options());
        if (!settings.exclude().isEmpty()) {
            arguments.add("--exclude");
            arguments.add(String.join(",", settings.exclude()));
        }
        arguments.addAll(parsed.programArguments());
        arguments.add(module.mainClass());
        out.println("native " + module.name() + "  -> " + shown(directory));
        return nativeLauncher.run(arguments, out, err);
    }

    /** Runs the native backend ({@code NativeImage.run}); a test replaces it. */
    interface NativeLauncher {
        int run(List<String> arguments, PrintStream out, PrintStream err);
    }

    /** Runs the native backend in a new JVM with the class path and the options of this one. */
    private static int inNewProcess(final List<String> arguments, final PrintStream out, final PrintStream err) {
        try {
            Class.forName("io.github.potjerodekool.nabu.nativeimage.NativeImage", false, BuildCommand.class.getClassLoader());
        } catch (final ClassNotFoundException | NoClassDefFoundError e) {
            throw new BuildException("the native backend is not installed. Install it with: nabu self-update --native");
        }
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("io.github.potjerodekool.nabu.nativeimage.NativeImage");
        command.addAll(arguments);
        try {
            final Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.INHERIT).start();
            try (var in = process.getInputStream()) {
                in.transferTo(out);
            }
            return process.waitFor();
        } catch (final IOException e) {
            throw new BuildException("cannot start the native backend: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException("interrupted", e);
        }
    }

    private static int reflectNative(final List<String> arguments, final PrintStream out, final PrintStream err) {
        final java.lang.reflect.Method run;
        try {
            run = Class.forName("io.github.potjerodekool.nabu.nativeimage.NativeImage").getMethod("run", List.class, PrintStream.class, PrintStream.class);
        } catch (final ClassNotFoundException | NoClassDefFoundError e) {
            throw new BuildException("the native backend is not installed. Install it with: nabu self-update --native");
        } catch (final NoSuchMethodException e) {
            throw new BuildException("the native backend does not fit this nabu (" + e.getMessage() + "); run: nabu self-update");
        }
        try {
            return (Integer) run.invoke(null, arguments, out, err);
        } catch (final java.lang.reflect.InvocationTargetException e) {
            throw new BuildException("the native backend failed: " + e.getCause(), e.getCause());
        } catch (final IllegalAccessException e) {
            throw new BuildException(e.toString(), e);
        }
    }

    private WorkspaceBuilder.Outcome buildForRun(final Parsed parsed, final Path projectFile, final Module module) {
        final WorkspaceBuilder.Options options = new WorkspaceBuilder.Options(parsed.offline(), parsed.update(), parsed.locked(), parsed.release()).withJobs(parsed.jobs()).withSelection(parsed.selection());
        final WorkspaceBuilder.Outcome outcome = builder().build(projectFile, List.of(module.name()), options);
        outcome.modules().forEach(m -> m.messages().forEach(message -> err.println(module.name() + ": " + message)));
        outcome.warnings().forEach(w -> err.println("warning: " + w));
        return outcome;
    }

    /** The module that {@code run} and {@code native} work on: the one named, or the only one with a main class. */
    private Module mainModule(final Parsed parsed, final Path projectFile) {
        final List<Module> modules;
        try {
            modules = Parser.parseProject(projectFile).modules();
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        final Module module;
        if (parsed.names().isEmpty()) {
            final List<Module> withMain = modules.stream().filter(m -> m.mainClass() != null).toList();
            if (withMain.size() != 1) {
                throw new BuildException(withMain.isEmpty()
                        ? "no module has a main class: set main in the [module] table of the module to run"
                        : "which module? " + withMain.stream().map(Module::name).toList() + " have a main class: nabu run <module>");
            }
            module = withMain.get(0);
        } else {
            module = modules.stream().filter(m -> m.name().equals(parsed.names().get(0))).findFirst()
                    .orElseThrow(() -> new BuildException("no module named " + parsed.names().get(0)));
            if (module.mainClass() == null) {
                throw new BuildException("module " + module.name() + " has no main class: set main in its [module] table");
            }
        }
        return module;
    }

    /**
     * Builds the modules, removes target/nabu of every module, builds them again and compares the two jars of every module, byte by byte
     * and (when they differ) entry by entry. The environment of both builds is the same: what is recorded is what a reader needs to repeat
     * it (JDK, system, SOURCE_DATE_EPOCH). The native executable is compared only with {@code --native}, see {@link #reproduceNative}.
     */
    private int reproduce(final Parsed parsed) {
        final Path projectFile = projectFile(parsed);
        final WorkspaceBuilder.Options options = new WorkspaceBuilder.Options(parsed.offline(), parsed.update(), parsed.locked(), parsed.release())
                .withJobs(parsed.jobs()).withSelection(parsed.selection());
        final WorkspaceBuilder.Outcome first = builder().build(projectFile, parsed.names(), options);
        final Path copies;
        final java.util.Map<String, Path> firstJars = new java.util.LinkedHashMap<>();
        try {
            copies = Files.createTempDirectory("nabu-reproduce");
            for (final WorkspaceBuilder.ModuleOutcome m : first.modules()) {
                final Path copy = copies.resolve(m.module() + ".jar");
                Files.copy(m.jar(), copy);
                firstJars.put(m.module(), copy);
            }
        } catch (final IOException e) {
            throw new BuildException("cannot keep the first build: " + e.getMessage(), e);
        }
        try {
            clean(parsed);
            final WorkspaceBuilder.Outcome second = builder().build(projectFile, parsed.names(), options);
            final String environment = environment();
            out.println("environment: " + environment);
            int different = 0;
            for (final WorkspaceBuilder.ModuleOutcome m : second.modules()) {
                final List<String> differences = io.github.potjerodekool.nabu.security.supply.JarDiff.compare(firstJars.get(m.module()), m.jar());
                io.github.potjerodekool.nabu.security.supply.Reproducibility.write(projectFile.toAbsolutePath().normalize().getParent(), m.module(), m.jar(),
                        differences.isEmpty(), differences, environment, java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                if (differences.isEmpty()) {
                    out.println(m.module() + ": reproducible (two clean builds gave the same bytes)");
                } else {
                    different++;
                    out.println(m.module() + ": NOT reproducible:");
                    differences.forEach(d -> out.println("    " + d));
                }
            }
            final int modules = second.modules().size();
            out.println(modules + (modules == 1 ? " module: " : " modules: ") + (modules - different) + " reproducible, " + different + " not");
            final int nativeResult = parsed.alsoNative() ? reproduceNative(parsed) : 0;
            return different == 0 && nativeResult == 0 ? 0 : 1;
        } finally {
            try (Stream<Path> walk = Files.walk(copies)) {
                for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            } catch (final IOException e) {
                // the copies are in the temporary directory; leaving them is harmless
            }
        }
    }

    /** What is recorded of the machine of a check. */
    private static String environment() {
        return "java " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + "), " + System.getProperty("os.name") + " "
                + System.getProperty("os.arch") + ", SOURCE_DATE_EPOCH " + (System.getenv("SOURCE_DATE_EPOCH") == null ? "not set" : System.getenv("SOURCE_DATE_EPOCH"));
    }

    /**
     * {@code reproduce --native}: makes the native executable of the module twice, each time in an empty output directory, and compares the two; if they differ it says in which sections.
     * It compares on this machine, with this toolchain: that two machines give the same bytes is not shown by it.
     */
    private int reproduceNative(final Parsed parsed) {
        // each build in a JVM of its own, as two nabu native commands would: what the backend keeps in memory after one build changes what the next one gives in the same JVM
        final NativeLauncher before = nativeLauncher;
        if (before == inProcess) {
            nativeLauncher = BuildCommand::inNewProcess;
        }
        try {
            return reproduceNativeTwice(parsed);
        } finally {
            nativeLauncher = before;
        }
    }

    private int reproduceNativeTwice(final Parsed parsed) {
        final Module module = mainModule(parsed, projectFile(parsed));
        final Path directory = module.directory().resolve("target").resolve("nabu").resolve("native");
        final byte[][] built = new byte[2][];
        Path executable = null;
        for (int i = 0; i < built.length; i++) {
            delete(directory);
            final int code = nativeImage(parsed);
            if (code != 0) {
                out.println(module.name() + " (native): not checked, the native build failed with exit code " + code);
                return 1;
            }
            executable = Files.isRegularFile(directory.resolve(module.name() + ".exe")) ? directory.resolve(module.name() + ".exe") : directory.resolve(module.name());
            try {
                built[i] = Files.readAllBytes(executable);
            } catch (final IOException e) {
                throw new BuildException("cannot read the executable " + executable + ": " + e.getMessage(), e);
            }
        }
        final List<String> differences = ExecutableDiff.compare(built[0], built[1]);
        io.github.potjerodekool.nabu.security.supply.Reproducibility.writeNative(projectFile(parsed).toAbsolutePath().normalize().getParent(), module.name(), executable,
                differences.isEmpty(), differences, environment(), java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
        if (differences.isEmpty()) {
            out.println(module.name() + " (native): reproducible (two builds gave the same " + built[0].length + " bytes)");
            return 0;
        }
        out.println(module.name() + " (native): NOT reproducible:");
        differences.forEach(d -> out.println("    " + d));
        return 1;
    }

    private static void delete(final Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        } catch (final IOException e) {
            throw new BuildException("cannot remove " + directory + ": " + e.getMessage(), e);
        }
    }

    private int clean(final Parsed parsed) {
        final Path projectFile = projectFile(parsed);
        final List<Module> modules;
        try {
            modules = Parser.parseProject(projectFile).modules();
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        int removed = 0;
        for (final Module module : modules) {
            final Path target = module.directory().resolve("target").resolve("nabu").toAbsolutePath().normalize();
            if (!target.startsWith(module.directory().toAbsolutePath().normalize()) || !Files.isDirectory(target)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(target)) {
                for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            } catch (final IOException e) {
                throw new BuildException("cannot remove " + target + ": " + e.getMessage(), e);
            }
            removed++;
        }
        out.println("removed target/nabu of " + removed + (removed == 1 ? " module" : " modules"));
        return 0;
    }

    private int deps(final Parsed parsed) {
        final List<WorkspaceBuilder.ModuleDependencies> all = builder().dependencies(projectFile(parsed), parsed.names(),
                new WorkspaceBuilder.Options(parsed.offline(), false, false, null));
        for (final WorkspaceBuilder.ModuleDependencies module : all) {
            out.println(module.module());
            module.modules().forEach(m -> out.println("  module " + m));
            for (final var artifact : module.artifacts()) {
                final String via = artifact.requestedBy();
                final int depth = via.split(" <- ").length - 2;
                final String scope = artifact.scope().equals("compile") ? "" : " (" + artifact.scope() + ")";
                out.println("  " + "  ".repeat(Math.max(depth, 0)) + artifact.coordinates() + scope);
            }
            module.warnings().forEach(w -> out.println("  warning: " + w));
        }
        return 0;
    }

    private int check(final Parsed parsed) {
        final Path projectFile = projectFile(parsed);
        final io.github.potjerodekool.tools.model.Project project;
        try {
            project = Parser.parseProject(projectFile);
        } catch (final ProjectException e) {
            throw new BuildException(e.getMessage(), e);
        }
        final List<String> problems = Checks.check(project, Runtime.version().feature());
        if (!problems.isEmpty()) {
            problems.forEach(p -> err.println(shown(projectFile) + ": " + p));
            return 1;
        }
        out.println(shown(projectFile) + ": " + project.modules().size() + (project.modules().size() == 1 ? " module" : " modules")
                + ", build order " + Checks.order(project).stream().map(Module::name).toList() + "; Java " + Runtime.version().feature()
                + " is in the range of every module");
        return 0;
    }

    private String shown(final Path path) {
        final Path normal = path.toAbsolutePath().normalize();
        return normal.startsWith(workingDirectory) ? workingDirectory.relativize(normal).toString().replace('\\', '/') : normal.toString();
    }

    private static String pad(final String text, final int width) {
        return text + " ".repeat(Math.max(0, width - text.length()));
    }
}
