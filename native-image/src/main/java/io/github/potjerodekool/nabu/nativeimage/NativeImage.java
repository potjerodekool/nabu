package io.github.potjerodekool.nabu.nativeimage;

import io.github.potjerodekool.nabu.compiler.NabuCompiler;
import io.github.potjerodekool.nabu.nativeimage.NativeImageArguments.UsageException;
import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.CompilerOptions;
import io.github.potjerodekool.nabu.util.BuildTimings;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * {@code nabu-native-image}: compiles a Java program that comes from jars or class directories to a native executable
 * with the LLVM backend, the way GraalVM's {@code native-image} does. The program is found from its main class, and
 * the {@code META-INF/native-image} configuration of the jars on the class path is used.
 */
public final class NativeImage {

    private NativeImage() {
    }

    public static void main(final String[] args) {
        System.exit(run(List.of(args), System.out, System.err));
    }

    /** Runs the command and returns the exit code. */
    public static int run(final List<String> args, final PrintStream out, final PrintStream err) {
        final NativeImageArguments arguments;
        try {
            arguments = NativeImageArguments.parse(args);
        } catch (final UsageException e) {
            err.println("nabu-native-image: " + e.getMessage());
            return 2;
        }
        return switch (arguments.action()) {
            case HELP -> {
                out.print(usage());
                yield 0;
            }
            case VERSION -> {
                out.println("nabu-native-image " + version());
                yield 0;
            }
            case DOCTOR -> Doctor.run(out);
            case BUILD -> build(arguments, out, err);
        };
    }

    static String version() {
        final String version = NativeImage.class.getPackage().getImplementationVersion();
        return version != null ? version : "0.1.0-SNAPSHOT";
    }

    static String usage() {
        return """
                Usage: nabu-native-image [options] class [imagename]
                       nabu-native-image [options] -jar jarfile [imagename]

                Compiles a Java program to a native executable.

                Options:
                  -cp, --class-path <path>   jars and directories, separated by '%s'; dir/* adds the jars of dir
                  -jar <file>                the program is a jar: Main-Class and Class-Path of its manifest
                  -o <name>                  name of the executable (default: the class or the jar)
                  -d, --output-dir <dir>     where the executable is written (default: the current directory)
                  --gc <BOEHM|NONE>           garbage collector (default BOEHM)
                  -O0 .. -O3, -Os, -Oz, --opt <level>
                                             optimization: NONE, DEFAULT, AGGRESSIVE, SIZE or SIZE_AGGRESSIVE
                                             (-O0 / -O1, -O2 / -O3, -Os / -Oz)
                  -g, --debug                emit full debug info (DWARF) in the executable; larger, but inlined JDK
                                             methods become frames of a stack trace too (off by default)
                  --strict, --no-fallback    fail when the program or its libraries call a method without implementation
                  --fail-on-differences      fail when <name>.differences.txt has a place where the executable can fail or
                                             differ from the JVM, those of the JDK included
                  --accept-differences <file>  the same, but the places of this earlier report are accepted: only new
                                             ones fail the build
                  --static                   link the toolchain runtime into the executable (the default on Windows: the
                                             executable needs no MinGW DLLs)
                  --dynamic                  do not (Windows: the executable needs the MinGW DLLs on the PATH)
                  --exclude <prefix>[,..]    treat the classes whose name starts with a prefix as not on the class
                                             path: calls into them stop the program at run time. For code that the
                                             program cannot reach in practice (the dialects of a database library
                                             that are not used) but that the analysis cannot rule out; this makes
                                             the executable and the build smaller
                  --include-locales <tag>[,..]  the languages (nl-NL,de) whose numbers and dates the executable writes as
                                             the JVM does (default: the language of this machine). About 2 MB more for
                                             another language than English of the United States
                  --strip                    strip the symbol table from the executable afterwards. Smaller, but stack
                                             traces lose their function names
                  --pgo <instrument|file>    profile-guided optimization: 'instrument' builds a program that counts what
                                             it does (run it under a workload with LLVM_PROFILE_FILE=x.profraw and
                                             NABU_PROFILE_WRITE_EVERY=5, merge with llvm-profdata of LLVM 22); a
                                             .profdata file builds with that profile. A profile belongs to the
                                             compiler version and to the program it was made from
                  --pgo-train <command>      the whole cycle in one build: build with counters, run <command> (it runs
                                             the program in $NABU_PGO_EXE under a workload and stops it; the counters
                                             go to $LLVM_PROFILE_FILE), merge, build with the profile, which stays
                                             next to the executable as <name>.profdata. About three
                                             times the build time; needs llvm-profdata 22 (PATH or
                                             NABU_LLVM_PROFDATA). Typically 15-25 percent faster
                  --keep-work                keep the directory with the intermediate files
                  --timings                  report the wall time, processor time and peak memory of each step of the
                                             build, also as <name>.timings.json next to the executable
                  --doctor                   check the toolchain this command needs
                  --version                  print the version
                  -h, --help                 this text

                Options of GraalVM's native-image that have no meaning here (-H:..., -R:..., --initialize-at-...,
                --no-fallback, ...) are accepted and ignored, with a warning, so existing command lines keep working.
                The configuration in META-INF/native-image of the jars is read as GraalVM reads it.
                """.formatted(java.io.File.pathSeparator);
    }

    private static int build(final NativeImageArguments arguments, final PrintStream out, final PrintStream err) {
        if (arguments.pgoTrain() != null) {
            return buildWithTraining(arguments, out, err);
        }
        return buildOnce(arguments, arguments.pgo(), out, err);
    }

    /** One build, with the profile-guided optimization mode {@code pgo} ({@code instrument}, a .profdata file or null). */
    private static int buildOnce(final NativeImageArguments arguments, final String pgo, final PrintStream out,
                                 final PrintStream err) {
        final String before = System.getProperty("nabu.pgo");
        if (pgo != null) {
            System.setProperty("nabu.pgo", pgo);
        } else {
            System.clearProperty("nabu.pgo");
        }
        try {
            return buildProgram(arguments, out, err);
        } finally {
            if (before != null) {
                System.setProperty("nabu.pgo", before);
            } else {
                System.clearProperty("nabu.pgo");
            }
        }
    }

    /**
     * The whole cycle: a build that counts, the training command (it runs the program, which writes the counts),
     * llvm-profdata merge, and the final build with the profile. The profile belongs to the IR of this compiler, so all
     * builds are done here, in one run. The profile stays next to the executable: two training runs need not count the
     * same, so a build is only repeated with the profile it was made with ({@code --pgo}).
     */
    private static int buildWithTraining(final NativeImageArguments arguments, final PrintStream out,
                                         final PrintStream err) {
        final Path outputDir = arguments.outputDir().toAbsolutePath().normalize();
        final Path pgoDir = outputDir.resolve(".nabu-pgo-" + arguments.imageName());
        final Path instrumentedDir = pgoDir.resolve("instrumented");
        final Path raw = pgoDir.resolve("training.profraw");
        final Path profile = outputDir.resolve(arguments.imageName() + ".profdata");
        try {
            deleteTree(pgoDir);
            Files.createDirectories(instrumentedDir);
            out.println("PGO 1/4: building the program with counters ...");
            int result = buildOnce(arguments.withOutputDir(instrumentedDir), "instrument", out, err);
            if (result != 0) {
                return result;
            }
            final Path exe = instrumentedDir.resolve(arguments.imageName() + executableSuffix());
            out.println("PGO 2/4: training: " + arguments.pgoTrain());
            final List<String> shell = executableSuffix().isEmpty()
                    ? List.of("sh", "-c", arguments.pgoTrain()) : List.of("cmd", "/c", arguments.pgoTrain());
            final ProcessBuilder training = new ProcessBuilder(shell).directory(instrumentedDir.toFile()).inheritIO();
            training.environment().put("NABU_PGO_EXE", exe.toString());
            training.environment().put("LLVM_PROFILE_FILE", raw.toString());
            // the program of a training run is usually killed, so it has no exit handler: it writes the counters now
            // and then
            training.environment().put("NABU_PROFILE_WRITE_EVERY", "5");
            final int trained = training.start().waitFor();
            if (trained != 0) {
                err.println("nabu-native-image: the training command failed with exit code " + trained);
                return 1;
            }
            if (!Files.isRegularFile(raw) || Files.size(raw) == 0) {
                err.println("nabu-native-image: the training run wrote no profile (" + raw + "): did the command start "
                        + "the program in $NABU_PGO_EXE, and did the program run for more than a few seconds?");
                return 1;
            }
            out.println("PGO 3/4: merging the profile ...");
            final String profdata = findProfdata();
            if (profdata == null) {
                err.println("nabu-native-image: llvm-profdata not found (of the same LLVM major version as the "
                        + "backend, 22); put it on the PATH or set NABU_LLVM_PROFDATA");
                return 1;
            }
            final int merged = new ProcessBuilder(profdata, "merge", raw.toString(), "-o", profile.toString())
                    .inheritIO().start().waitFor();
            if (merged != 0) {
                err.println("nabu-native-image: llvm-profdata merge failed with exit code " + merged);
                return 1;
            }
            out.println("PGO 4/4: building the program with the profile ...");
            result = buildOnce(arguments, profile.toString(), out, err);
            if (result == 0 && !arguments.keepWork()) {
                deleteTree(pgoDir);
            }
            if (result == 0) {
                out.println("The profile is kept: " + profile + " (--pgo with it repeats this build)");
            }
            return result;
        } catch (final IOException e) {
            err.println("nabu-native-image: " + e.getMessage());
            return 1;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("nabu-native-image: interrupted");
            return 1;
        }
    }

    /** llvm-profdata of the LLVM major version of the backend: NABU_LLVM_PROFDATA, the PATH, or the usual LLVM directories. */
    static String findProfdata() {
        final String set = System.getenv("NABU_LLVM_PROFDATA");
        if (set != null && !set.isBlank()) {
            return set;
        }
        final List<String> dirs = new ArrayList<>();
        final String path = System.getenv("PATH");
        if (path != null) {
            dirs.addAll(List.of(path.split(java.io.File.pathSeparator)));
        }
        dirs.addAll(List.of("C:\\Program Files\\LLVM\\bin", "/usr/lib/llvm-22/bin", "/opt/homebrew/opt/llvm/bin",
                "/usr/local/opt/llvm/bin"));
        for (final String name : List.of("llvm-profdata-22", "llvm-profdata")) {
            for (final String dir : dirs) {
                for (final String suffix : List.of("", ".exe")) {
                    final Path candidate = Path.of(dir, name + suffix);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toString();
                    }
                }
            }
        }
        return null;
    }

    private static int buildProgram(final NativeImageArguments arguments, final PrintStream out, final PrintStream err) {
        for (final String warning : arguments.warnings()) {
            err.println("nabu-native-image: warning: " + warning);
        }
        for (final Path entry : arguments.classPath()) {
            if (!Files.exists(entry)) {
                err.println("nabu-native-image: class path entry not found: " + entry);
                return 2;
            }
        }
        if (!ClassPaths.contains(arguments.classPath(), arguments.mainClass())) {
            err.println("nabu-native-image: class " + arguments.mainClass() + " not found on the class path");
            return 2;
        }

        final Path outputDir = arguments.outputDir().toAbsolutePath().normalize();
        final Path work = outputDir.resolve(".nabu-build-" + arguments.imageName());
        try {
            deleteTree(work);
            final Path sources = Files.createDirectories(work.resolve("src"));
            final Path classes = Files.createDirectories(work.resolve("out"));
            Files.createDirectories(outputDir);
            final String blocked = notWritable(outputDir.resolve(arguments.imageName() + executableSuffix()));
            if (blocked != null) {
                err.println("nabu-native-image: " + blocked);
                return 1;
            }

            final List<Path> entries = new ArrayList<>(arguments.classPath());
            final List<Locale> locales = LocaleData.locales(arguments.locales());
            if (locales.isEmpty()) {
                System.clearProperty("nabu.locales");
            } else {
                final Path localeData = work.resolve("locale-data");
                LocaleData.write(localeData, locales);
                entries.add(localeData);
                System.setProperty("nabu.locales",
                        locales.stream().map(Locale::toLanguageTag).collect(Collectors.joining(",")));
            }
            final String classPath = entries.stream()
                    .map(p -> p.toAbsolutePath().toString())
                    .collect(Collectors.joining(java.io.File.pathSeparator));
            final CompilerOptions options = new CompilerOptions.CompilerOptionsBuilder()
                    .option(CompilerOption.SOURCE_PATH, sources.toString())
                    .option(CompilerOption.CLASS_OUTPUT, classes.toString())
                    .option(CompilerOption.CLASS_PATH, classPath)
                    .option(CompilerOption.BACKEND, "LLVM")
                    .option(CompilerOption.GC, arguments.gc())
                    .option(CompilerOption.OPT, arguments.opt())
                    .option(CompilerOption.DEBUG, Boolean.toString(arguments.debug()))
                    .option(CompilerOption.MAIN_CLASS, arguments.mainClass())
                    .option(CompilerOption.IMAGE_NAME, arguments.imageName())
                    .build();

            final List<String> errors = new ArrayList<>();
            final NabuCompiler compiler = new NabuCompiler();
            compiler.setListener(diagnostic -> {
                final String message = diagnostic.getKind() + ": " + diagnostic.getMessage(Locale.getDefault());
                if (diagnostic.getKind() == io.github.potjerodekool.nabu.tools.diagnostic.Diagnostic.Kind.ERROR) {
                    errors.add(message);
                }
                err.println(message);
            });
            System.setProperty("nabu.link.static", Boolean.toString(arguments.staticLink()));
            if (!arguments.excludes().isEmpty()) {
                System.setProperty("nabu.reachability.exclude", String.join(",", arguments.excludes()));
            }
            out.println("Building " + arguments.mainClass() + " ...");
            final long start = System.nanoTime();
            final int result;
            if (arguments.timings()) {
                BuildTimings.start("sources and class path");
            }
            try {
                result = compiler.compile(options);
            } catch (final RuntimeException e) {
                err.println("nabu-native-image: the build failed: " + e.getMessage());
                return 1;
            } finally {
                // also of a build that fails: what took the time until then
                report(BuildTimings.stop(), outputDir.resolve(arguments.imageName() + ".timings.json"), out);
            }
            if (result != 0) {
                err.println("nabu-native-image: the build failed"
                        + (errors.isEmpty() ? " (see the messages above)" : ""));
                return 1;
            }

            final String exeName = arguments.imageName() + executableSuffix();
            final Path built = find(classes, exeName);
            if (built == null) {
                err.println("nabu-native-image: no executable was produced; has " + arguments.mainClass()
                        + " a main method?");
                return 1;
            }
            if (arguments.strict()) {
                final List<String> missing = unresolvedOutsideTheJdk(
                        built.toAbsolutePath().getParent().resolve(arguments.imageName() + ".unresolved.txt"));
                if (!missing.isEmpty()) {
                    err.println("nabu-native-image: --strict: the program calls " + missing.size()
                            + " method(s) of its own or of its libraries that have no implementation (native "
                            + "methods?); they would stop it at run time:");
                    missing.stream().limit(30).forEach(m -> err.println("  " + m));
                    if (missing.size() > 30) {
                        err.println("  ... " + (missing.size() - 30) + " more");
                    }
                    return 1;
                }
            }
            if (arguments.failOnDifferences() && !differencesAccepted(arguments, built.toAbsolutePath().getParent(), outputDir, err)) {
                return 1;
            }
            final Path exe = outputDir.resolve(exeName);
            Files.copy(built, exe, StandardCopyOption.REPLACE_EXISTING);
            exe.toFile().setExecutable(true);
            if (arguments.strip()) {
                try {
                    new ProcessBuilder("strip", exe.toString()).inheritIO().start().waitFor();
                } catch (final Exception e) {
                    err.println("nabu-native-image: strip failed: " + e.getMessage());
                }
            }
            // after strip: the record names the hash of the file that is kept
            io.github.potjerodekool.nabu.compiler.backend.native_llvm.BuildRecord.carry(built.toAbsolutePath(), exe);
            final Path lib = built.toAbsolutePath().getParent().resolve("lib");
            if (Files.isDirectory(lib)) {
                copyTree(lib, outputDir.resolve("lib"));
            }
            // the reports the backend points to are kept next to the executable
            for (final String report : List.of(".unresolved.txt", ".warnings.txt", ".differences.txt")) {
                final Path reportFile = built.toAbsolutePath().getParent().resolve(arguments.imageName() + report);
                if (Files.isRegularFile(reportFile)) {
                    Files.copy(reportFile, outputDir.resolve(reportFile.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            out.printf("Built %s in %.1f s%n", exe, (System.nanoTime() - start) / 1e9);
            if (!arguments.keepWork()) {
                deleteTree(work);
            }
            return 0;
        } catch (final IOException e) {
            err.println("nabu-native-image: " + describe(e));
            return 1;
        }
    }

    private static void report(final List<BuildTimings.Step> steps, final Path file, final PrintStream out)
            throws IOException {
        if (!steps.isEmpty()) {
            out.print(BuildTimings.table(steps));
            Files.writeString(file, BuildTimings.json(steps));
        }
    }

    /**
     * A file system exception has the file as its message and the reason separately; without the reason the user
     * only sees a path (after minutes of work, when the executable that is still running cannot be replaced).
     */
    static String describe(final IOException e) {
        if (e instanceof java.nio.file.FileSystemException f && f.getFile() != null) {
            final String reason = f.getReason() != null ? f.getReason() : f.getClass().getSimpleName();
            return "cannot write " + f.getFile() + ": " + reason
                    + (f.getOtherFile() != null ? " (to " + f.getOtherFile() + ")" : "")
                    + ". Is the program still running?";
        }
        return e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /** An executable that is still running cannot be replaced on Windows: say so before the build, not after it. */
    static String notWritable(final Path exe) {
        if (!Files.isRegularFile(exe)) {
            return null;
        }
        try (var ignored = Files.newByteChannel(exe, StandardOpenOption.WRITE)) {
            return null;
        } catch (final IOException e) {
            return describe(e);
        }
    }

    /** Prefixes of the names (package.Class_member) of classes of the JDK and of the runtime. */
    private static final List<String> JDK_PREFIXES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.",
            "io.github.potjerodekool.nabu.");

    /**
     * Whether every place of the differences report is one of the accepted report. If not, the new ones are said and the report is put
     * next to where the executable would have been.
     */
    private static boolean differencesAccepted(final NativeImageArguments arguments, final Path builtDir, final Path outputDir,
                                               final PrintStream err) throws IOException {
        final String name = arguments.imageName() + ".differences.txt";
        final Path accepted = arguments.acceptedDifferences();
        final Path kept = outputDir.resolve(name);
        // the report of this build would replace the accepted one, and the next build would pass with the new places in it
        if (accepted != null && Files.exists(kept) && Files.isSameFile(accepted, kept)) {
            err.println("nabu-native-image: --accept-differences: " + accepted + " is where this build writes its report; keep the accepted report elsewhere");
            return false;
        }
        final Set<String> added = new LinkedHashSet<>(Differences.read(builtDir.resolve(name)));
        if (accepted != null) {
            added.removeAll(Differences.read(accepted));
        }
        if (added.isEmpty()) {
            return true;
        }
        Files.copy(builtDir.resolve(name), kept, StandardCopyOption.REPLACE_EXISTING);
        err.println("nabu-native-image: " + added.size() + " places where the executable can fail or differ from the JVM"
                + (accepted == null ? "" : " that " + accepted + " does not have") + " (see " + kept + "):");
        added.stream().limit(30).forEach(p -> err.println("  " + p));
        if (added.size() > 30) {
            err.println("  ... " + (added.size() - 30) + " more");
        }
        return false;
    }

    /**
     * The unresolved functions of the report (see NativeLLVMBackend) that belong to the program or its libraries. The
     * JDK itself always has some: its natives that the program never reaches in practice.
     */
    static List<String> unresolvedOutsideTheJdk(final Path report) throws IOException {
        if (!Files.isRegularFile(report)) {
            return List.of();
        }
        return Files.readAllLines(report).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .filter(name -> JDK_PREFIXES.stream().noneMatch(name::startsWith))
                .toList();
    }

    static String executableSuffix() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? ".exe" : "";
    }

    private static Path find(final Path dir, final String fileName) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(p -> p.getFileName().toString().equals(fileName) && Files.isRegularFile(p))
                    .findFirst().orElse(null);
        }
    }

    private static void copyTree(final Path from, final Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (final Path source : (Iterable<Path>) walk::iterator) {
                final Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(final Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (final Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
