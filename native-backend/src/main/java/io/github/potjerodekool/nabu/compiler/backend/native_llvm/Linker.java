package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.CompileOptions;
import io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.GarbageCollector;
import io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.GarbageCollectors;
import io.github.potjerodekool.nabu.util.CompileException;

import java.io.File;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Linkt één of meer object files naar een uitvoerbaar bestand.
 *
 * Platform → linker:
 *   Windows  → gcc (MinGW/SEH); MSVC-targets worden expliciet geweigerd
 *   macOS    → clang
 *   Linux    → gcc
 *
 * Het target-triple wordt door de caller bepaald (zie
 * {@link #guessTargetTriple(String)}); {@link #hostTriple()} geeft het
 * LLVM-triple van het huidige systeem.
 */
public class Linker {

    private Linker() {}

    public static void link(Path objectFile,
                             Path executable,
                             String targetTriple,
                             CompileOptions.GcStrategy gcStrategy) throws CompileException {
        link(List.of(objectFile), executable, targetTriple, gcStrategy, false);
    }

    public static void link(List<Path> objectFiles,
                             Path       executable,
                             String     targetTriple,
                             CompileOptions.GcStrategy gcStrategy) throws CompileException {
        link(objectFiles, executable, targetTriple, gcStrategy, false);
    }

    /**
     * As above, with {@code debugInfo}: the C runtime is compiled with full DWARF ({@code -g}) when it is on. The line
     * tables of the compiled program itself are emitted by the backend ({@link DebugLines}) and do not depend on it.
     */
    public static List<String> link(List<Path> objectFiles,
                             Path       executable,
                             String     targetTriple,
                             CompileOptions.GcStrategy gcStrategy,
                             boolean    debugInfo) throws CompileException {
        final boolean apple = targetTriple != null && targetTriple.contains("apple");
        List<Path> runtimeObjects = cachedRuntime(targetTriple, gcStrategy, debugInfo);
        if (apple && debugInfo && runtimeObjects != null && !objectFiles.isEmpty()) {
            runtimeObjects = besideTheProgram(runtimeObjects, objectFiles.get(0).toAbsolutePath().getParent());
        }
        List<String> cmd = buildCommand(objectFiles, executable, targetTriple, gcStrategy, runtimeObjects, debugInfo);
        if (apple) {
            linkWithLineTables(cmd, objectFiles, executable, debugInfo);
        } else {
            run(cmd);
        }
        return cmd;
    }

    /**
     * Copies the cached objects of the runtime into {@code nabu-runtime} next to the objects of the program. The debug map of a macOS executable
     * names every object file, and {@code -oso_prefix} leaves out one directory only: with the objects in the cache, the place of the cache was
     * in the executable, and two builds with two caches differed.
     */
    static List<Path> besideTheProgram(final List<Path> runtimeObjects, final Path programDirectory) throws CompileException {
        try {
            final Path directory = java.nio.file.Files.createDirectories(programDirectory.resolve("nabu-runtime"));
            final List<Path> copies = new ArrayList<>();
            for (final Path object : runtimeObjects) {
                final Path copy = directory.resolve(object.getFileName().toString());
                java.nio.file.Files.copy(object, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                copies.add(copy);
            }
            return copies;
        } catch (IOException e) {
            throw new CompileException("Could not copy the runtime objects next to the program: " + e.getMessage(), e);
        }
    }

    /** macOS: links twice, to get the line tables into the executable ({@link MacLineTables}). */
    private static void linkWithLineTables(final List<String> cmd,
                                           final List<Path> objectFiles,
                                           final Path executable,
                                           final boolean debugInfo) throws CompileException {
        Path work = null;
        try {
            work = java.nio.file.Files.createTempDirectory("nabu-lines");
            final List<String> withSections = new ArrayList<>(cmd);
            withSections.addAll(MacLineTables.sectionArguments(work));
            run(withSections);
            // with debugInfo the names in the debug map are relative to the directory of the objects (-oso_prefix)
            final Path objectDirectory = debugInfo && !objectFiles.isEmpty()
                    ? objectFiles.get(0).toAbsolutePath().getParent() : null;
            if (MacLineTables.collect(executable, objectDirectory, work)) {
                run(withSections);
            }
        } catch (IOException e) {
            throw new CompileException("Could not add the line tables to " + executable + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompileException("Linker onderbroken", e);
        } finally {
            if (work != null) MacLineTables.delete(work);
        }
    }

    private static void run(final List<String> cmd) throws CompileException {
        try {
            final ProcessBuilder linker = new ProcessBuilder(cmd).redirectErrorStream(true);
            // Apple's linker writes the modification time of every object file into the debug map of the executable: zero instead, so that the same
            // input gives the same bytes. Other linkers do not read the variable.
            linker.environment().put("ZERO_AR_DATE", "1");
            Process process = linker.start();
            String output = new String(process.getInputStream().readAllBytes());
            int    exit   = process.waitFor();
            if (exit != 0)
                throw new CompileException(
                    "Linker failed (exit " + exit + "):\n" + output);
        } catch (IOException e) {
            throw new CompileException(
                "Could not start the linker: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CompileException("Linker onderbroken", e);
        }
    }

    /**
     * Bouwt de commandoregel voor het gegeven target. Package-private zodat de
     * tests kunnen controleren dat het juiste platformpad gekozen wordt zonder
     * een echte linkerdraai te doen.
     */
    static List<String> buildCommand(List<Path> objects,
                                     Path exe,
                                     String triple,
                                     CompileOptions.GcStrategy gcStrategy) throws CompileException {
        return buildCommand(objects, exe, triple, gcStrategy, null, false);
    }

    /**
     * As above; with {@code runtimeObjects} the runtime is linked from these object files instead of being compiled
     * from its sources in the same command (see {@link RuntimeObjects}).
     */
    static List<String> buildCommand(List<Path> objects,
                                     Path exe,
                                     String triple,
                                     CompileOptions.GcStrategy gcStrategy,
                                     List<Path> runtimeObjects) throws CompileException {
        return buildCommand(objects, exe, triple, gcStrategy, runtimeObjects, false);
    }

    /**
     * As above, with {@code debugInfo}: {@code -g}/{@code -gdwarf-4} is only added when it is on. That flag makes the
     * C runtime carry full DWARF; the line tables of the compiled program are in its object files already and are not
     * touched by the linker.
     */
    static List<String> buildCommand(List<Path> objects,
                                     Path exe,
                                     String triple,
                                     CompileOptions.GcStrategy gcStrategy,
                                     List<Path> runtimeObjects,
                                     boolean debugInfo) throws CompileException {
        List<String> cmd = new ArrayList<>();
        if (triple != null && triple.contains("windows")) {
            if (triple.contains("gnu")) {
                // MinGW (SEH) pad: link met gcc en compileer+link de nabu
                // runtime mee (voor de SEH-persoonlijkheid nabu_seh_personality,
                // nabu_throw/_Unwind, nabu_init_object, etc.). gcc koppelt
                // libgcc_s_seh automatisch.
                cmd.add(resolveCompiler("gcc"));
                if (debugInfo) { cmd.add("-g"); cmd.add("-gdwarf-4"); }
                // LLVM's lld links the same objects in seconds where GNU ld needs minutes for a program of
                // hundreds of megabytes of objects with debug information (10 minutes against 2 seconds).
                final Path lld = findLld();
                if (lld != null) {
                    cmd.add("-B" + lld.getParent());
                    cmd.add("-fuse-ld=lld");
                }
                cmd.add("-o"); cmd.add(exe.toString());
                objects.forEach(o -> cmd.add(argument(o)));
                addRuntime(cmd, gcStrategy, runtimeObjects);
                addGcLibraries(cmd, gcStrategy);
                // Winsock: java.net and the NIO channels of the runtime (jcl_lite.c).
                cmd.add("-lws2_32");
                // The main thread runs Java too, and a Windows program has the stack its file says (1 MB): the 64 MB that
                // the interpreter asks of a Linux process (nabu_interp_init), reserved here, committed as it is used.
                cmd.add("-Wl,--stack," + (64L << 20));
                // No link time in the PE header (and in the debug directory): the same inputs give the same executable.
                // Windows does not use it to load a program; both lld and GNU ld know the option.
                cmd.add("-Wl,--no-insert-timestamp");
                if (linkStatic()) {
                    // The MinGW runtime (libgcc, libwinpthread, libstdc++) inside the executable: it then runs
                    // without the toolchain's bin directory on the PATH, and an older libwinpthread-1.dll that comes
                    // first on the PATH (from another program) cannot make it fail to start (0xC0000139).
                    cmd.add("-static");
                }
            } else {
                throw new CompileException(msvcUnsupported(triple));
            }
        } else if (triple != null && triple.contains("apple")) {
            cmd.add("clang");
            if (debugInfo) {
                cmd.add("-g");
                // The debug information stays in the object files; the executable only says where they are. Without this, the path of the output
                // directory is in it: two builds of the same program in two directories differed. A debugger finds them from the output directory.
                if (!objects.isEmpty()) {
                    // Two -Xlinker, not -Wl,: a comma in the path would otherwise start another option of the linker.
                    cmd.add("-Xlinker"); cmd.add("-oso_prefix");
                    cmd.add("-Xlinker"); cmd.add(objects.get(0).toAbsolutePath().getParent() + "/");
                }
            }
            cmd.add("-o"); cmd.add(exe.toString());
            objects.forEach(o -> cmd.add(argument(o)));
            addRuntime(cmd, gcStrategy, runtimeObjects);
            addGcLibraries(cmd, gcStrategy);
            cmd.add("-lm");
        } else {
            cmd.add("gcc");
            if (debugInfo) { cmd.add("-g"); }
            cmd.add("-rdynamic");
            // Not position independent: a PIE of this size carries 28 MB of relative relocations that are all processed
            // at start and make 23 MB of read-only data private (petstore: 19 MB less resident, same speed).
            // -Dnabu.link.pie=true links a PIE again.
            if (!"true".equalsIgnoreCase(System.getProperty("nabu.link.pie"))) {
                cmd.add("-no-pie");
            }
            // Full RELRO: every address of a library is filled in at start and the table is then read-only, so that it cannot be overwritten.
            // -Dnabu.link.bindNow=false binds lazily again.
            if (!"false".equalsIgnoreCase(System.getProperty("nabu.link.bindNow", "true"))) {
                cmd.add("-Wl,-z,relro,-z,now");
            }
            // libgcc (the unwinder) inside the executable: a slim container then needs no libgcc_s.so.1
            if (!"false".equalsIgnoreCase(System.getProperty("nabu.link.staticLibgcc", "true"))) {
                cmd.add("-static-libgcc");
            }
            cmd.add("-o"); cmd.add(exe.toString());
            objects.forEach(o -> cmd.add(argument(o)));
            addRuntime(cmd, gcStrategy, runtimeObjects);
            addGcLibraries(cmd, gcStrategy);
            cmd.add("-lm");
        }
        return cmd;
    }

    /**
     * The {@code ld.lld} to link with, or null for the linker of the toolchain: found through
     * {@code -Dnabu.lld=<path>}, the PATH or the LLVM installation (LLVM_HOME, Program Files); switched off with
     * {@code -Dnabu.link.lld=false}.
     */
    static Path findLld() {
        if (!"false".equalsIgnoreCase(System.getProperty("nabu.link.lld"))) {
            final String prop = System.getProperty("nabu.lld");
            if (prop != null && !prop.isBlank()) {
                return java.nio.file.Files.isRegularFile(Path.of(prop)) ? Path.of(prop).toAbsolutePath() : null;
            }
            final Path onPath = findOnPath(executableName("ld.lld"));
            if (onPath != null) return onPath.toAbsolutePath();
            final String home = System.getenv("LLVM_HOME");
            final List<Path> dirs = new ArrayList<>();
            if (home != null && !home.isBlank()) dirs.add(Path.of(home, "bin"));
            dirs.add(Path.of("C:/Program Files/LLVM/bin"));
            for (final Path dir : dirs) {
                final Path candidate = dir.resolve(executableName("ld.lld"));
                if (java.nio.file.Files.isRegularFile(candidate)) return candidate;
            }
        }
        return null;
    }

    /**
     * The MinGW runtime is linked into the executable, unless {@code -Dnabu.link.static=false} says otherwise (the
     * executable then needs the DLLs of the toolchain on the PATH).
     */
    static boolean linkStatic() {
        final String value = System.getProperty("nabu.link.static");
        return value == null || Boolean.parseBoolean(value);
    }

    /** The runtime as compiled objects when we have them, else as the sources the compiler gets in the command. */
    /**
     * An input file on the command line. The paths come from whoever asked for the compilation (also a client of the compiler daemon): one that starts with
     * {@code -} would be read as an option, and {@code @} as a file of options, so such a path is made absolute.
     */
    static String argument(final Path input) {
        final String text = input.toString();
        return text.startsWith("-") || text.startsWith("@") ? input.toAbsolutePath().toString() : text;
    }

    private static void addRuntime(List<String> cmd,
                                   CompileOptions.GcStrategy gcStrategy,
                                   List<Path> runtimeObjects) {
        if (runtimeObjects == null) {
            addRuntimeSources(cmd, gcStrategy);
        } else {
            runtimeObjects.forEach(o -> cmd.add(argument(o)));
        }
    }

    /**
     * The compiled runtime from the cache (compiled now when it is not there yet), or null when the target is not
     * one we link or the compilation fails: the link command then compiles the sources itself.
     */
    private static List<Path> cachedRuntime(String triple, CompileOptions.GcStrategy gcStrategy, boolean debugInfo) {
        final List<String> flags = new ArrayList<>();
        final String compiler;
        if (triple != null && triple.contains("windows")) {
            if (!triple.contains("gnu")) {
                return null;
            }
            compiler = resolveCompiler("gcc");
            if (debugInfo) {
                flags.add("-g");
                flags.add("-gdwarf-4");
            }
        } else if (triple != null && triple.contains("apple")) {
            compiler = "clang";
            if (debugInfo) {
                flags.add("-g");
            }
        } else {
            compiler = "gcc";
            if (debugInfo) {
                flags.add("-g");
            }
        }
        flags.addAll(runtimeOptimizationFlags());
        final GarbageCollector gc = GarbageCollectors.of(gcStrategy);
        flags.addAll(gc.compileFlags());
        flags.addAll(vendoredCollectorIncludes(gc));
        final List<Path> sources = runtimeSources(gc);
        return RuntimeObjects.get(sources, compiler, flags, triple, unpackedRuntime(sources));
    }

    /**
     * How the C runtime is optimized: {@code -O2} (it was compiled without any optimization, so every check of a cast,
     * every monitor and every function of the class library written in C ran as unoptimized code), without the
     * type-based aliasing rules, which a runtime that reads object headers through several pointer types does not
     * keep. {@code -Dnabu.runtime.opt=-O0} (any flags, separated by spaces) replaces them.
     */
    static List<String> runtimeOptimizationFlags() {
        final String value = System.getProperty("nabu.runtime.opt");
        if (value == null) {
            // -Dnabu.framePointers=true (perf -g) also keeps the frame pointer of the functions of the C runtime
            return Boolean.getBoolean("nabu.framePointers")
                    ? List.of("-O2", "-fno-strict-aliasing", "-fno-omit-frame-pointer")
                    : List.of("-O2", "-fno-strict-aliasing");
        }
        final List<String> flags = new ArrayList<>();
        for (final String flag : value.trim().split(" +")) {
            if (!flag.isEmpty()) {
                flags.add(flag);
            }
        }
        return flags;
    }

    private static void addRuntimeSources(List<String> cmd,
                                          CompileOptions.GcStrategy gcStrategy) {
        final GarbageCollector gc = GarbageCollectors.of(gcStrategy);
        cmd.addAll(runtimeOptimizationFlags());
        cmd.addAll(gc.compileFlags());
        cmd.addAll(vendoredCollectorIncludes(gc));
        final List<Path> sources = runtimeSources(gc);
        final Path unpacked = unpackedRuntime(sources);
        if (unpacked != null) {
            cmd.addAll(RuntimeObjects.pathMapping(unpacked));
        }
        sources.forEach(src -> cmd.add(src.toString()));
    }

    /**
     * With -Dnabu.gc.vendored=true the include paths of runtime/bdwgc: {@code include} for {@code <gc.h>} and
     * {@code <gc/gc_mark.h>} as the headers of an installed libgc have them, {@code include/gc} for the {@code private/}
     * headers of the collector's own sources.
     */
    private static List<String> vendoredCollectorIncludes(final GarbageCollector gc) {
        if (!(gc instanceof io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.BoehmGarbageCollector)
                || !io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.BoehmGarbageCollector.vendored()) {
            return List.of();
        }
        final Path main = runtimeSource();
        if (main == null) {
            return List.of();
        }
        final Path include = main.resolveSibling("bdwgc").resolve("include");
        return List.of("-I" + include, "-I" + include.resolve("gc"));
    }

    /**
     * MSVC-targets kunnen nog niet gelinkt worden. De backend emitteert een
     * DWARF/LSDA-unwind met de eigen personality {@code nabu_seh_personality}
     * uit {@code runtime/nabu_runtime.c}; dat mechanisme bestaat niet in een
     * MSVC-CRT. MSVC heeft daarvoor een ander mechanisme nodig (x64 scope
     * tables + {@code __C_specific_handler}), wat nog niet geïmplementeerd is.
     *
     * Vroeger probeerde deze tak clang met {@code -lmsvcrt} aan te roepen, maar
     * voegde de runtime niet toe aan de linkregel. Dat eindigde in
     * {@code undefined symbol: nabu_throw} zonder uitleg. Nu stappen we met een
     * concrete reden af en wijzen we naar het wel ondersteunde pad.
     */
    private static String msvcUnsupported(String triple) {
        return "Linking for an MSVC target is not supported yet (" + triple + ").\n"
             + "The exception mechanism of this backend is based on DWARF/LSDA\n"
             + "(nabu_seh_personality + its own LSDA personality in runtime/nabu_runtime.c),\n"
             + "which does not exist in an MSVC CRT; MSVC uses x64 scope tables with "
             + "__C_specific_handler.\n"
             + "On Windows, use the MinGW/SEH target, for example "
             + "CompileOptions.forTarget(\"x86_64-w64-windows-gnu\").";
    }

    /**
     * Locatie van nabu_runtime.c. Eerst via de systeemproperty
     * {@code nabu.runtime}, dan de env-var {@code NABU_RUNTIME_SRC}; dan het
     * repo-relatieve {@code runtime/nabu_runtime.c}; als laatste fallback de
     * in de plugin-jar gebundelde kopie ({@code nabu/runtime/nabu_runtime.c},
     * uitgepakt naar een temp-dir). Die bundel dekt een maven-deployment
     * zonder repo-checkout.
     */
    private static Path runtimeSource() {
        String prop = System.getProperty("nabu.runtime");
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        String env = System.getenv("NABU_RUNTIME_SRC");
        if (env != null && !env.isBlank()) return Path.of(env);
        Path guess = Path.of("runtime", "nabu_runtime.c");
        if (java.nio.file.Files.exists(guess)) return guess;
        return bundledRuntime("nabu_runtime.c");
    }

    /**
     * Alle C-bronnen die meegecompileerd worden: de runtime (SEH/personality,
     * objectmodel) en jcl_lite (java.lang/java.util-implmentaties). Siblings
     * van {@link #runtimeSource()}; ontbrekende siblings worden overgeslagen.
     */
    private static List<Path> runtimeSources(final GarbageCollector gc) {
        Path main = runtimeSource();
        if (main == null) return List.of();
        List<Path> srcs = new ArrayList<>();
        srcs.add(main);
        Path jcl = main.resolveSibling("jcl_lite.c");
        if (java.nio.file.Files.exists(jcl)) srcs.add(jcl);
        // the collector: a file of its own next to the others
        Path collector = main.resolveSibling(gc.runtimeSource());
        if (java.nio.file.Files.exists(collector)) srcs.add(collector);
        if (gc instanceof io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.BoehmGarbageCollector
                && io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.BoehmGarbageCollector.vendored()) {
            Path bdwgc = main.resolveSibling("gc_bdwgc.c");
            if (java.nio.file.Files.exists(bdwgc)) srcs.add(bdwgc);
        }
        // Open world: the bytecode interpreter loads classes that are not part of the program (-Dnabu.interpreter=true)
        if (Boolean.getBoolean("nabu.interpreter")) {
            for (String name : new String[] {"nabu_interpreter.c", "nabu_classfile.c"}) {
                Path src = main.resolveSibling(name);
                if (java.nio.file.Files.exists(src)) srcs.add(src);
            }
        }
        // PGO profile runtime: linked when -Dnabu.pgo.pipeline starts with pgo-instr-gen
        String pgoPipeline = System.getProperty("nabu.pgo.pipeline");
        if ((pgoPipeline != null && pgoPipeline.startsWith("pgo-instr-gen")) || NativeLLVMBackend.pgoInstrument()) {
            Path profileRt = main.resolveSibling("nabu_profile_rt.c");
            if (java.nio.file.Files.exists(profileRt)) srcs.add(profileRt);
        }
        return srcs;
    }

    private static Path bundledRuntimeCache;

    /** The directory that the bundled runtime was unpacked into, when these sources are in it; null for sources of the user's own. */
    private static Path unpackedRuntime(final List<Path> sources) {
        final Path dir = bundledRuntimeCache;
        return dir != null && !sources.isEmpty() && dir.equals(sources.get(0).getParent()) ? dir : null;
    }

    private static Path bundledRuntime(String fileName) {
        try {
            if (bundledRuntimeCache != null
                    && java.nio.file.Files.exists(bundledRuntimeCache.resolve(fileName))) {
                return bundledRuntimeCache.resolve(fileName);
            }

            final ClassLoader loader = Linker.class.getClassLoader();
            if (loader == null) {
                return null;
            }

            try (var in = loader.getResourceAsStream("nabu/runtime/" + fileName)) {
                if (in == null) {
                    return null;
                }

                final Path dir = java.nio.file.Files.createTempDirectory("nabu-runtime");
                final Path src = dir.resolve(fileName);
                java.nio.file.Files.copy(in, src,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                final List<String> extras = new ArrayList<>(List.of("nabu_runtime.c", "nabu_runtime.h", "jcl_lite.c", "nabu_gc.h",
                        "gc_boehm.c", "gc_none.c", "gc_bdwgc.c", "nabu_profile_rt.c", "nabu_interpreter.c", "nabu_interpreter.h", "nabu_locale.h",
                        "nabu_classfile.c", "nabu_unicode.h", "nabu_fileio.h", "nabu_nio.h", "nabu_inflater.h",
                        "nabu_deflater.h", "nabu_npe.h", "nabu_interp_mem.h", "nabu_net.h", "nabu_unixfs.h"));
                // the sources of the collector (-Dnabu.gc.vendored=true), listed in bdwgc/FILES
                try (var list = loader.getResourceAsStream("nabu/runtime/bdwgc/FILES")) {
                    if (list != null) {
                        extras.add("bdwgc/FILES");
                        for (final String line : new String(list.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                            if (!line.isBlank()) {
                                extras.add("bdwgc/" + line.trim());
                            }
                        }
                    }
                }
                for (final String extra : extras) {
                    if (extra.equals(fileName)) continue;
                    try (var e = loader.getResourceAsStream("nabu/runtime/" + extra)) {
                        if (e != null) {
                            java.nio.file.Files.createDirectories(dir.resolve(extra).getParent());
                            java.nio.file.Files.copy(e, dir.resolve(extra),
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }

                bundledRuntimeCache = dir;
                return src;
            }
        } catch (java.io.IOException e) {
            return null;
        }
    }

    /**
     * Resolveert het pad van een build-tool (gcc/clang). Zoekvolgorde:
     * <ol>
     *   <li>systeemproperty {@code nabu.<tool>}</li>
     *   <li>env-var {@code NABU_<TOOL>}</li>
     *   <li>de map uit {@link #toolchainBin()} (property {@code nabu.toolchain.bin}
     *       of env-var {@code NABU_TOOLCHAIN_BIN})</li>
     *   <li>de PATH</li>
     *   <li>gangbare Windows-installatielocaties</li>
     * </ol>
     * Wordt niets gevonden, dan wordt de kale toolnaam teruggegeven; de
     * {@link ProcessBuilder} probeert die dan zelf te vinden.
     */
    public static String resolveCompiler(String tool) {
        String prop = System.getProperty("nabu." + tool);
        if (prop != null && !prop.isBlank()) return prop;
        String env = System.getenv("NABU_" + tool.toUpperCase());
        if (env != null && !env.isBlank()) return env;

        String exe = executableName(tool);
        Path toolchainBin = toolchainBin();
        if (toolchainBin != null) {
            Path candidate = toolchainBin.resolve(exe);
            if (java.nio.file.Files.exists(candidate)) return candidate.toString();
        }

        Path onPath = findOnPath(exe);
        if (onPath != null) return onPath.toString();

        for (Path c : wellKnownWindowsToolDirs()) {
            Path candidate = c.resolve(exe);
            if (java.nio.file.Files.exists(candidate)) return candidate.toString();
        }

        return tool;
    }

    /**
     * Map waarin de native toolchain (gcc/clang) staat, indien geconfigureerd
     * via de systeemproperty {@code nabu.toolchain.bin} of de env-var
     * {@code NABU_TOOLCHAIN_BIN}. {@code null} als er niets is geconfigureerd.
     * Vooral nuttig wanneer de MinGW-bin niet op de PATH staat: dezelfde map
     * kan dan ook aan een subprocess worden doorgegeven zodat de runtime-DLL's
     * (libgcc_s_seh-1.dll e.d.) worden gevonden.
     */
    public static Path toolchainBin() {
        String prop = System.getProperty("nabu.toolchain.bin");
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        String env = System.getenv("NABU_TOOLCHAIN_BIN");
        if (env != null && !env.isBlank()) return Path.of(env);
        return null;
    }

    private static String executableName(final String tool) {
        final var os = System.getProperty("os.name", "").toLowerCase();
        final var windows = os.contains("win");
        return "gcc".equals(tool)
                ? (windows ? "gcc.exe" : "gcc")
                : (windows ? tool + ".exe" : tool);
    }

    private static List<Path> wellKnownWindowsToolDirs() {
        final List<Path> dirs = new ArrayList<>();

        // Gangbare MinGW/MSYS-installaties. Geen machine-specifieke paden: een
        // eigen installatie hoort via nabu.toolchain.bin / NABU_TOOLCHAIN_BIN.
        dirs.add(Path.of("C:\\mingw64\\bin"));
        dirs.add(Path.of("C:\\msys64\\mingw64\\bin"));
        dirs.add(Path.of("C:\\msys64\\ucrt64\\bin"));
        dirs.add(Path.of("C:\\ProgramData\\mingw64\\mingw64\\bin"));
        return dirs;
    }

    private static Path findOnPath(final String exe) {
        final String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) return null;

        for (String entry : pathEnv.split(File.pathSeparator)) {
            if (entry.isBlank()) continue;
            try {
                Path candidate = Path.of(entry).resolve(exe);
                if (java.nio.file.Files.isExecutable(candidate)) return candidate;
            } catch (InvalidPathException ignored) {
                // Onbruikbare PATH-entry: overslaan.
            }
        }

        return null;
    }

    private static void addGcLibraries(List<String> cmd,
                                        CompileOptions.GcStrategy gcStrategy) {
        cmd.addAll(GarbageCollectors.of(gcStrategy).linkFlags());
    }

    /**
     * On macOS Homebrew keeps libgc outside the directories the compiler searches (/opt/homebrew on Apple Silicon,
     * /usr/local on Intel). The prefix that holds gc.h, when there is one, so that no one has to set C_INCLUDE_PATH
     * and LIBRARY_PATH.
     */
    public static java.util.Optional<String> homebrewPrefix() {
        if (!System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            return java.util.Optional.empty();
        }
        for (String prefix : new String[] {"/opt/homebrew", "/usr/local"}) {
            if (java.nio.file.Files.isRegularFile(Path.of(prefix, "include", "gc.h"))) {
                return java.util.Optional.of(prefix);
            }
        }
        return java.util.Optional.empty();
    }

    /**
     * Kiest het target-triple voor codegen + linken wanneer de caller er geen
     * expliciet (CompileOptions.targetTriple) opgaf. Op Windows prefereren we
     * het MinGW/SEH-triple ({@code x86_64-w64-windows-gnu}) zodra daar een gcc
     * gevonden wordt: onze runtime en de Itanium-LSDA/personality draaien op
     * de GNU-toolchain (libgcc_s_seh). Zonder gcc vallen we terug op de
     * LLVM-default (windows-msvc).
     */
    public static String guessTargetTriple(final String defaultTriple) {
        final String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("win")) {
            return defaultTriple;
        }
        final String gcc = resolveCompiler("gcc");
        final boolean hasGcc = !"gcc".equals(gcc) && java.nio.file.Files.exists(Path.of(gcc));
        return hasGcc ? "x86_64-w64-windows-gnu" : defaultTriple;
    }

    /**
     * Retourneert het LLVM-triple van het huidige systeem.
     */
    public static String hostTriple() {
        String os   = System.getProperty("os.name",  "").toLowerCase();
        String arch = System.getProperty("os.arch",  "").toLowerCase();
        String llvmArch = (arch.contains("aarch64") || arch.contains("arm64"))
                ? "aarch64" : "x86_64";
        if (os.contains("win"))
            return llvmArch + "-pc-windows-msvc";
        if (os.contains("mac") || os.contains("darwin"))
            return llvmArch + "-apple-macosx13.0";
        return llvmArch + "-unknown-linux-gnu";
    }
}
