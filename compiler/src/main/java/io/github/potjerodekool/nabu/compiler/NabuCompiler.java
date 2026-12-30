package io.github.potjerodekool.nabu.compiler;

import io.github.potjerodekool.nabu.compiler.annotation.processing.*;
import io.github.potjerodekool.nabu.compiler.annotation.processing.java.element.ElementWrapperFactory;
import io.github.potjerodekool.nabu.compiler.ast.symbol.module.impl.Modules;
import io.github.potjerodekool.nabu.backend.CompileOptions;
import io.github.potjerodekool.nabu.backend.nativeimage.NativeImageConfigScanner;
import io.github.potjerodekool.nabu.backend.ir.IrGeneratingVisitor;
import io.github.potjerodekool.nabu.backend.ir.Optimizer;
import io.github.potjerodekool.nabu.backend.ir.SsaBuilder;
import io.github.potjerodekool.nabu.compiler.extension.BackendManager;
import io.github.potjerodekool.nabu.compiler.extension.PluginRegistry;
import io.github.potjerodekool.nabu.compiler.impl.AnnotatePhase;
import io.github.potjerodekool.nabu.compiler.impl.CompilerDiagnosticListener;
import io.github.potjerodekool.nabu.compiler.impl.LambdaToMethodPhase;
import io.github.potjerodekool.nabu.compiler.impl.LanguageLevelChecker;
import io.github.potjerodekool.nabu.compiler.incremental.IncrementalBuildState;
import io.github.potjerodekool.nabu.compiler.resolve.asm.AsmClassElementLoader;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.BytecodeReachabilityCompiler;
import io.github.potjerodekool.nabu.util.BuildTimings;
import io.github.potjerodekool.nabu.tools.*;
import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.compiler.io.impl.NabuCFileManager;
import io.github.potjerodekool.nabu.tools.diagnostic.ConsoleDiagnosticListener;
import io.github.potjerodekool.nabu.tools.diagnostic.DefaultDiagnostic;
import io.github.potjerodekool.nabu.tools.diagnostic.Diagnostic;
import io.github.potjerodekool.nabu.tools.diagnostic.DiagnosticListener;
import io.github.potjerodekool.nabu.tree.CompilationUnit;
import io.github.potjerodekool.nabu.tree.ImportItem;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.util.CompileException;

import javax.annotation.processing.Processor;
import javax.lang.model.element.TypeElement;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

import static io.github.potjerodekool.nabu.compiler.backend.lower.Lower.lower;
import static io.github.potjerodekool.nabu.compiler.impl.CheckPhase.check;
import static io.github.potjerodekool.nabu.compiler.impl.EnterPhase.enterPhase;
import static io.github.potjerodekool.nabu.compiler.resolve.impl.ResolverPhase.resolvePhase;
import static io.github.potjerodekool.nabu.compiler.impl.TransformPhase.transform;

public class NabuCompiler implements Compiler {

    private Path targetDirectory = Paths.get("output");
    private final CompilerDiagnosticListener compilerDiagnosticListener = new CompilerDiagnosticListener(new ConsoleDiagnosticListener());
    private ByteCodeGeneratorListener byteCodeGeneratorListener = DevNullByteCodeGeneratorListener.INSTANCE;

    public void setListener(final DiagnosticListener listener) {
        compilerDiagnosticListener.setListener(listener);
    }

    public void setByteCodeGeneratorListener(final ByteCodeGeneratorListener byteCodeGeneratorListener) {
        this.byteCodeGeneratorListener = byteCodeGeneratorListener;
    }

    /** The loader of the processor path, closed when the compilation ends (an open jar cannot be deleted on Windows). */
    private ClassLoader processorLoader;

    /** The time of a phase, on stderr, with -Dnabu.timing=true (it is noise in a build otherwise). */
    private static void timing(final String line) {
        if (Boolean.getBoolean("nabu.timing")) {
            System.err.println(line);
        }
    }

    @Override
    public int compile(final CompilerOptions compilerOptions) {
        try {
            return compileWith(compilerOptions);
        } finally {
            if (processorLoader instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (final Exception ignored) {
                    // nothing to do: the compilation is over
                }
            }
            processorLoader = null;
        }
    }

    private int compileWith(final CompilerOptions compilerOptions) {
        try (final var compilerContext = configure(compilerOptions)) {
            final var fullOptions = compilerContext.getCompilerOptions();

            final var fileManager = compilerContext.getFileManager();

            final var pluginErrors = compilerContext.getPluginRegistry().getErrors();
            if (!pluginErrors.isEmpty()) {
                pluginErrors.forEach(message -> compilerDiagnosticListener.report(
                        new DefaultDiagnostic(Diagnostic.Kind.ERROR, message, null)));
                return -1;
            }

            final var versionErrors = fullOptions.validateVersions();
            if (!versionErrors.isEmpty()) {
                versionErrors.forEach(message -> compilerDiagnosticListener.report(
                        new DefaultDiagnostic(Diagnostic.Kind.ERROR, message, null)));
                return -1;
            }

            // Only what a LanguageParser reads is compiled. A LanguageSupport (Java, Kotlin) is there to read source files
            // for their symbols (see ClassFinder), so that a .nabu file can use them, not to compile them.
            final var kindsToCompile = new ArrayList<>(compilerContext.getPluginRegistry()
                    .getSourceKindsForCompilation());
            if (fullOptions.getOption(CompilerOption.COMPILE_LANGUAGE_SUPPORT).map("true"::equals).orElse(false)) {
                kindsToCompile.addAll(compilerContext.getPluginRegistry()
                        .getLanguageSupportManager()
                        .getSourceKinds());
            }
            final var sourceFileKinds = kindsToCompile.toArray(FileObject.Kind[]::new);
            final var sourceFiles = resolveSourceFiles(fileManager, sourceFileKinds);

            final var incremental = isIncremental(fullOptions);
            Path incrementalStateFile = null;
            IncrementalBuildState previousState = null;

            if (incremental) {
                incrementalStateFile = IncrementalBuildState.stateFile(targetDirectory);

                if (IncrementalBuildState.isUpToDate(incrementalStateFile, fullOptions, sourceFiles)) {
                    compilerDiagnosticListener.report(new DefaultDiagnostic(
                            Diagnostic.Kind.NOTE,
                            "Incremental compilation skipped: all sources are up to date.",
                            null
                    ));
                    return 0;
                }

                previousState = IncrementalBuildState.read(incrementalStateFile);
            }

            final var compilationUnits = processFiles(sourceFiles, compilerContext);

            if (compilationUnits.isEmpty()
                    && compilerDiagnosticListener.getErrorCount() > 0) {
                // Er zijn fouten gerapporteerd waardoor geen enkele
                // compilatie-unit overbleef: signaal een falende build.
                return -1;
            }

            final Map<String, List<String>> producedBySource = incremental ? new HashMap<>() : null;
            final var result = generateCode(compilerContext, compilationUnits, fullOptions, producedBySource);

            if (incremental && result == 0) {
                IncrementalBuildState.write(
                        incrementalStateFile,
                        IncrementalBuildState.configFingerprint(fullOptions),
                        producedBySource,
                        sourceFiles
                );
                IncrementalBuildState.deleteStaleClasses(
                        targetDirectory,
                        previousState,
                        producedBySource.values()
                );
            }

            return result;
        } catch (final Exception e) {
            e.printStackTrace(System.err);
            throw new RuntimeException(e);
        }
    }

    private int generateCode(final CompilerContextImpl compilerContext,
                             final List<CompilationUnit> compilationUnits,
                             final CompilerOptions compilerOptions,
                             final Map<String, List<String>> producedBySource) throws CompileException {
        final var backend = getBackendName(compilerOptions);
        final var targetVersion = compilerOptions.getTargetVersion();

        final var codeBackend = BackendManager.createBackend(
                backend,
                compilerContext.getPluginRegistry(),
                compilerContext
        );

        if (codeBackend != null) {
            // Batch-compilatie over álle compilatie-eenheden (niet per CU):
            // object-model relaties over klassen heen (super-velden,
            // override-slots, super-constructor-ketens) moeten ook over
            // bronbestanden heen in één backend-run worden opgelost.
            final var gcStrategy = getGcStrategy(compilerOptions);
            final var optLevel = getOptLevel(compilerOptions);
            final var debugInfo = getDebugInfo(compilerOptions);
            final var classPath = getClassPath(compilerOptions);
            final var compileOptions = new CompileOptions(
                    optLevel,
                    debugInfo,
                    null,
                    gcStrategy,
                    targetVersion,
                    classPath
            ).withEntry(
                    compilerOptions.getOption(CompilerOption.MAIN_CLASS).filter(s -> !s.isBlank()).orElse(null),
                    compilerOptions.getOption(CompilerOption.IMAGE_NAME).filter(s -> !s.isBlank()).orElse(null));
            final var allModules = new ArrayList<io.github.potjerodekool.nabu.backend.ir.IRModule>();

            BuildTimings.step("IR of the sources");
            final long irGenStart = System.nanoTime();
            for (final var compilationUnit : compilationUnits) {
                final String sourceName = producedBySource != null
                        ? IncrementalBuildState.normalizePath(compilationUnit.getFileObject().getFileName())
                        : null;

                final IrGeneratingVisitor visitor = new IrGeneratingVisitor();
                visitor.acceptTree(compilationUnit, null);
                io.github.potjerodekool.nabu.backend.ir.IRModule.linkNests(visitor.getModules());

                for (final var module : visitor.getModules()) {
                    // Type-inferentie vóór SSA (per module)
                for (final var fn : module.functions()) {
                    if (!fn.isExternal()) {
                        new io.github.potjerodekool.nabu.backend.ir.optimize.TypeInference().run(fn);
                    }
                }
                    SsaBuilder.run(module);

                    // Optimalisatie wordt uitgesteld tot na de closure, zodat de inliner
                    // een globale callee-map over alle modules (bron + closure) heeft.
                    allModules.add(module);

                    if (producedBySource != null) {
                        producedBySource.computeIfAbsent(sourceName, k -> new ArrayList<>())
                                .add(module.name.replace('.', '/') + ".class");
                    }
                }
            }

            final long irGenMillis = (System.nanoTime() - irGenStart) / 1_000_000L;
            timing("[NabuCompiler] Nabu-source IR-generatie (" + allModules.size()
                    + " modules): " + irGenMillis + " ms");

            // Een gesloten-wereld-backend (LLVM) krijgt ook de bytecode van de
            // JDK en van de libraries op het classpath die het programma kan
            // bereiken: vanaf de aanroepen in de broncode en de klassen uit de
            // GraalVM-reflectie-configuratie (META-INF/native-image/**).
            if (codeBackend.compilesLibraryBytecode()) {
                // The closure and everything it needs (class nodes, shapes) lives in this method only: its
                // frame is gone before the backend runs, so the memory can be reclaimed for the code generation.
                BuildTimings.step("closure and lowering of class files");
                codeBackend.registerReflection(
                        addLibraryClosure(allModules, compileOptions, compilerOptions, compilerContext, classPath));
            }

            // Everything the backend needs is in allModules now. The trees and the symbols of the source and of the
            // classes it resolved are not: for a large program they are memory the code generation can use.
            if (codeBackend.compilesLibraryBytecode()) {
                try {
                    compilationUnits.clear();
                } catch (final UnsupportedOperationException e) {
                    // an immutable list: the caller keeps its trees
                }
                compilerContext.releaseSymbols();
            }

            try {
                final long backendStart = System.nanoTime();
                codeBackend.compileAll(allModules, compileOptions, targetDirectory);
                final long backendMillis = (System.nanoTime() - backendStart) / 1_000_000L;
                timing("[NabuCompiler] Backend (codegen/optimalisatie/linken): "
                        + backendMillis + " ms");
            } catch (final CompileException e) {
                compilerDiagnosticListener.report(new DefaultDiagnostic(
                        Diagnostic.Kind.ERROR,
                        e.getMessage() != null ? e.getMessage() : "Backend fout",
                        null
                ));
                return -1;
            }
            return 0;
        } else {
            return -1;
        }
    }

    /** @return what has to be readable through reflection without a configuration naming it */
    private List<io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig.ReflectEntry> addLibraryClosure(final ArrayList<io.github.potjerodekool.nabu.backend.ir.IRModule> allModules,
                                   final CompileOptions compileOptions,
                                   final CompilerOptions compilerOptions,
                                   final CompilerContextImpl compilerContext,
                                   final List<Path> classPath) {
                // Lambdas and method references from source become real
                // classes, as LambdaMetafactory would make them at run time.
                final var lambdaNumbers = new io.github.potjerodekool.nabu.compiler.backend.bytecode.LambdaClassNumbers();
                allModules.addAll(io.github.potjerodekool.nabu.compiler.backend.bytecode.SourceLambdaLowering
                        .lower(java.util.List.copyOf(allModules), lambdaNumbers));

                final var alreadyCompiled = new java.util.HashSet<String>();
                for (final var module : allModules) {
                    alreadyCompiled.add(module.name);
                }

                final var configRoots = new ArrayList<Path>();
                configRoots.add(targetDirectory);
                configRoots.addAll(classPath);
                final var nativeImageConfigs = NativeImageConfigScanner.scan(configRoots);
                final var resources = io.github.potjerodekool.nabu.backend.nativeimage.NativeImageResources
                        .collect(nativeImageConfigs, configRoots);
                final var reflectionRoots = new ArrayList<>(nativeImageConfigs.stream()
                        .flatMap(config -> config.reflectEntries().stream())
                        .toList());
                // A configuration that only names such a class (as the tracing agent writes it) would otherwise leave
                // its constructor out of the reflection data.
                for (final var entry : List.copyOf(reflectionRoots)) {
                    if (BytecodeReachabilityCompiler.isReflectivelyInstantiated(entry.name())) {
                        reflectionRoots.add(new io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig
                                .ReflectEntry(entry.name(), true, false, false, false, List.of(), List.of()));
                    }
                }
                // ServiceLoader: the services files of the class path are resources, their providers are created
                // through reflection.
                final var applicationResources = new java.util.TreeMap<>(resources.resources());
                final var serviceFiles = io.github.potjerodekool.nabu.compiler.backend.bytecode.ServiceFiles
                        .scan(classPath);
                serviceFiles.files().forEach(applicationResources::putIfAbsent);
                for (final String provider : serviceFiles.providers()) {
                    reflectionRoots.add(new io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig
                            .ReflectEntry(provider, true, false, false, false, List.of(), List.of()));
                }
                final var builtIn = io.github.potjerodekool.nabu.compiler.backend.bytecode.BuiltInProcessors
                        .scan(classPath);
                builtIn.resources().forEach(applicationResources::putIfAbsent);
                // Their elements and the defaults of those are read through reflection.
                for (final String annotation : builtIn.annotations()) {
                    reflectionRoots.add(new io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig
                            .ReflectEntry(annotation, false, false, true, false, List.of(), List.of()));
                }
                // Tests of a test runner: JUnit reads them through reflection.
                final var tests = io.github.potjerodekool.nabu.compiler.backend.bytecode.TestClasses
                        .scan(classPath);
                final var testEntries = tests.reflectEntries();
                reflectionRoots.addAll(testEntries);
                if (!tests.topLevel().isEmpty()) {
                    applicationResources.putIfAbsent(
                            io.github.potjerodekool.nabu.compiler.backend.bytecode.TestClasses.RESOURCE,
                            List.of(tests.resource()));
                }
                // Class-based resource bundles: ResourceBundle instantiates
                // them reflectively.
                final var bundleClasses = new java.util.LinkedHashSet<>(resources.bundleClasses());
                for (final var compiled : alreadyCompiled) {
                    if (resources.isBundleClass(compiled)) {
                        bundleClasses.add(compiled);
                    }
                }
                for (final var bundleClass : bundleClasses) {
                    reflectionRoots.add(new io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig
                            .ReflectEntry(bundleClass, true, false, false, false, List.of(), List.of()));
                }

                // The class with main of a program that comes from jars is a root, as if its configuration named it.
                if (compileOptions.mainClass() != null) {
                    reflectionRoots.add(new io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig
                            .ReflectEntry(compileOptions.mainClass(), false, false, true, false, List.of(), List.of()));
                }

                final var jdkHomeOverride = compilerOptions.getOption(CompilerOption.BYTECODE_JDK_HOME)
                        .orElse(null);
                final var reachabilityCompiler = new BytecodeReachabilityCompiler(
                        compilerContext.getFileManager(),
                        alreadyCompiled,
                        jdkHomeOverride
                );
                reachabilityCompiler.setLambdaNumbers(lambdaNumbers);
                reachabilityCompiler.setApplicationResources(applicationResources);
                reachabilityCompiler.setDynamicAccess(
                        io.github.potjerodekool.nabu.compiler.backend.bytecode.ProxySpecs.resolve(
                                java.util.stream.Stream.concat(
                                        nativeImageConfigs.stream()
                                                .flatMap(config -> config.proxyEntries().stream())
                                                .map(io.github.potjerodekool.nabu.backend.nativeimage
                                                        .GraalVMNativeImageConfig.ProxyEntry::interfaceNames),
                                        builtIn.annotations().stream().map(List::of))
                                        .toList(),
                                compilerContext),
                        io.github.potjerodekool.nabu.compiler.backend.bytecode.ReflectionMethods.resolve(
                                reflectionRoots, compilerContext));
                final long reachStart = System.nanoTime();
                // allModules bevat op dit punt alleen de Nabu-source-modules:
                // de sluiting volgt hun aanroepen.
                final var closureModules = reachabilityCompiler.compileClosure(reflectionRoots, java.util.List.copyOf(allModules));
                allModules.addAll(closureModules);

                // Cross-module optimalisatie: globale inliner over alle modules (bron + closure),
                // gevolgd door de per-functie passes. -Dnabu.optimizeClosure=false schakelt het uit.
                if (!"false".equals(System.getProperty("nabu.optimizeClosure", "true"))) {
                    BuildTimings.step("IR optimizer");
                    final var optimized = io.github.potjerodekool.nabu.backend.ir.Optimizer.optimizeAll(allModules);
                    allModules.clear();
                    allModules.addAll(optimized);
                }
                final long reachMillis = (System.nanoTime() - reachStart) / 1_000_000L;
                timing("[NabuCompiler] Bytecode reachability closure + lowering: "
                        + reachMillis + " ms (" + allModules.size() + " modules in total)");
                if (Boolean.getBoolean("nabu.closureStats")) {
                    printClosureStats(allModules);
                }
                return testEntries;
    }

    /** -Dnabu.closureStats=true: modules, functions and instructions of the closure per package (three segments). */
    private static void printClosureStats(final List<io.github.potjerodekool.nabu.backend.ir.IRModule> modules) {
        final var stats = new java.util.TreeMap<String, long[]>();
        for (final var module : modules) {
            final String[] parts = String.valueOf(module.name).replace('.', '/').split("/");
            final String pkg = String.join(".", java.util.Arrays.copyOf(parts, Math.min(3, Math.max(1, parts.length - 1))));
            final long[] row = stats.computeIfAbsent(pkg, k -> new long[3]);
            row[0]++;
            for (final var fn : module.functions()) {
                row[1]++;
                for (final var block : fn.blocks()) {
                    row[2] += block.instructions().size();
                }
            }
        }
        long total = stats.values().stream().mapToLong(r -> r[2]).sum();
        System.err.println("[closureStats] instructions in total: " + total);
        stats.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[2], a.getValue()[2]))
                .limit(60)
                .forEach(e -> System.err.println("[closureStats] " + e.getKey() + ": modules " + e.getValue()[0]
                        + ", functions " + e.getValue()[1] + ", instructions " + e.getValue()[2]
                        + " (" + 100 * e.getValue()[2] / Math.max(1, total) + "%)"));
    }

    private boolean isIncremental(final CompilerOptions compilerOptions) {
        return compilerOptions.getClassOutput().isPresent()
                && compilerOptions.getOption(CompilerOption.INCREMENTAL, false, Boolean.class);
    }

    private String getBackendName(final CompilerOptions compilerOptions) {
        return compilerOptions.getOption(CompilerOption.BACKEND)
                .orElse("ASM");
    }

    /**
     * GC-strategie voor de native backend, via de {@code --gc} compiler-optie
     * (bv. {@code -Pllvm}'s {@code compilerArgs} in een Maven-build: {@code
     * <arg>--gc=BOEHM</arg>}). Standaard {@code NONE} (stack-alloca, zoals
     * voorheen) om bestaand gedrag voor bestaande builds/tests niet te
     * wijzigen — maar let op: {@code NONE} is alleen geschikt wanneer geen
     * object een functie-aanroep moet overleven (dus niet voor exceptions
     * die verder dan hun eigen frame moeten propageren, of voor objecten die
     * worden teruggegeven/opgeslagen). Onbekende waarden vallen terug op
     * {@code NONE} met een waarschuwing, in plaats van een onduidelijke
     * runtime-crash later.
     */
    /**
     * Optimalisatieniveau voor de native backend, via de {@code --opt}
     * compiler-optie ({@code NONE}, {@code DEFAULT} of {@code AGGRESSIVE}).
     * Standaard {@code DEFAULT} (ongewijzigd bestaand gedrag: LLVM's
     * "default&lt;O2&gt;"-pijplijn, inclusief de LLVM-inliner). Diagnostisch
     * gebruik: {@code --opt=NONE} draait alleen {@code mem2reg} (geen
     * inlining, geen SROA) — nuttig om uit te sluiten dat LLVM's O2-pijplijn
     * (met name de inliner) een probleem veroorzaakt bij de niet-standaard
     * Itanium-landingpad-over-Windows-SEH exception-opzet van deze backend.
     */
    private static List<Path> getClassPath(final CompilerOptions compilerOptions) {
        return compilerOptions.getOption(CompilerOption.CLASS_PATH)
                .map(value -> java.util.Arrays.stream(value.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                        .filter(s -> !s.isBlank())
                        .map(Paths::get)
                        .toList())
                .orElse(List.of());
    }

    private CompileOptions.OptLevel getOptLevel(final CompilerOptions compilerOptions) {
        final var raw = compilerOptions.getOption(CompilerOption.OPT).orElse(null);

        if (raw == null || raw.isBlank()) {
            return CompileOptions.OptLevel.DEFAULT;
        }

        try {
            return CompileOptions.OptLevel.valueOf(raw.trim().toUpperCase());
        } catch (final IllegalArgumentException e) {
            System.err.println("nabu: unknown --opt value '" + raw
                    + "', use NONE, DEFAULT, AGGRESSIVE, SIZE or SIZE_AGGRESSIVE. Falling back to DEFAULT.");
            return CompileOptions.OptLevel.DEFAULT;
        }
    }

    /**
     * Whether the native backend emits full debug info (DWARF), via the {@code --debug} compiler option. Off by
     * default: the object files and the executable stay much smaller. Stack traces keep the method names and, for the
     * program's own source, the file and line either way (the backend's line tables).
     */
    private boolean getDebugInfo(final CompilerOptions compilerOptions) {
        return compilerOptions.getOption(CompilerOption.DEBUG, false, Boolean.class);
    }

    private CompileOptions.GcStrategy getGcStrategy(final CompilerOptions compilerOptions) {
        final var raw = compilerOptions.getOption(CompilerOption.GC).orElse(null);

        // BOEHM by default: the LLVM backend always compiles JDK bytecode, and
        // its startup (System/FileDescriptor init) keeps objects past the frame
        // that allocated them, which NONE's stack allocation cannot survive.
        if (raw == null || raw.isBlank()) {
            return CompileOptions.GcStrategy.BOEHM;
        }

        try {
            return CompileOptions.GcStrategy.valueOf(raw.trim().toUpperCase());
        } catch (final IllegalArgumentException e) {
            System.err.println("nabu: unknown --gc value '" + raw
                    + "', use NONE or BOEHM. Falling back to BOEHM.");
            return CompileOptions.GcStrategy.BOEHM;
        }
    }

    @Override
    public CompilerContextImpl configure(final CompilerOptions compilerOptions) {
        final var fullOptions = withDefaults(compilerOptions);

        final var fileManager = new NabuCFileManager();
        fileManager.processOptions(fullOptions);
        final var compilerContext = new CompilerContextImpl(
                fileManager,
                fullOptions,
                new PluginRegistry(),
                AsmClassElementLoader::new
        );
        setup(fileManager, fullOptions);

        return compilerContext;
    }

    private CompilerOptions withDefaults(final CompilerOptions compilerOptions) {
        final var original = (CompilerOptions.CompilerOptionsImpl) compilerOptions;
        final var newOptions = new HashMap<>(original.options());

        if (!original.hasOption(CompilerOption.SOURCE_OUTPUT)) {
            original.getOption(CompilerOption.CLASS_OUTPUT).ifPresent(optionValue ->
                    newOptions.put(CompilerOption.SOURCE_OUTPUT, optionValue));
        }

        return new CompilerOptions.CompilerOptionsImpl(newOptions);
    }

    private void setup(final NabuCFileManager fileManager,
                       final CompilerOptions compilerOptions) {
        fileManager.processOptions(compilerOptions);

        compilerOptions.getClassOutput()
                .ifPresent(path -> this.targetDirectory = path);
    }

    private List<FileObject> resolveSourceFiles(final FileManager fileManager,
                                                final FileObject.Kind... kind) {
        return fileManager.getFilesForLocation(
                StandardLocation.SOURCE_PATH,
                kind
        );
    }

    private List<CompilationUnit> processFiles(final List<FileObject> files,
                                               final CompilerContextImpl compilerContext) {
        var compilationUnits = new ArrayList<>(parseFiles(files, compilerContext));

        final var release = compilerContext.getCompilerOptions().getRelease();
        if (release.isPresent()) {
            for (final var unit : compilationUnits) {
                LanguageLevelChecker.check(unit, release.get(), compilerDiagnosticListener);
            }
        }
        if (compilerDiagnosticListener.getErrorCount() > 0) {
            return List.of();
        }

        // Systeemmodules moeten bekend zijn vóór er een package/import wordt
        // opgezocht: het completeren van de unnamed module vult de zichtbare
        // pakketten uit de exports van alle gekende modules. Gebeurt dat pas
        // ná de enter-phase, dan is de unnamed module al compleet (leeg) en
        // blijven types uit JDK-modules (bijv. javax.annotation.processing)
        // onvindbaar.
        Modules.getInstance(compilerContext)
                .initAllModules();

        compilationUnits = compilationUnits.stream()
                .map(fileObjectAndCompilationUnit ->
                        enterPhase(fileObjectAndCompilationUnit, compilerContext))
                .collect(Collectors.toCollection(ArrayList::new));

        // Import scopes vroegtijdig vullen (vóór lazy klassymbol-completion
        // en vóór de resolutie): anders kan de volgorde van completies de
        // star-import definities 'verbruiken'.
        compilationUnits.forEach(unit ->
                compilerContext.getTypeEnter().fillImportsForUnit(unit));

        final var generatedUnits = runAnnotationProcessors(compilerContext, compilationUnits);

        // Maximaal één compilatie-eenheid per bronbestand. Een gegenereerd
        // .java-bestand dat al op de source-path staat (bijv. wanneer build-
        // helper gegenereerde bronnen als sourceroot toevoegt) mag niet als
        // aparte eenheid worden toegevoegd — anders wordt dezelfde klasse
        // tweemaal binnengevoegd (dubbele member-registratie, verloren
        // gesynthetiseerde constructor, dubbel gegenereerde bytecode).
        final var sourcePaths = compilationUnits.stream()
                .map(CompilationUnit::getFileObject)
                .map(FileObject::getFileName)
                .map(IncrementalBuildState::normalizePath)
                .collect(Collectors.toSet());

        generatedUnits.removeIf(generatedUnit ->
                sourcePaths.contains(
                        IncrementalBuildState.normalizePath(generatedUnit.getFileObject().getFileName())
                ));

        compilationUnits.addAll(generatedUnits);

        compilationUnits = compilationUnits.stream()
                .map(it -> resolvePhase(it, compilerContext))
                .map(it -> AnnotatePhase.annotate(it, compilerContext))
                .map(it -> transform(it, compilerContext))
                .map(it -> check(it, compilerContext, compilerDiagnosticListener))
                .collect(Collectors.toCollection(ArrayList::new));

        for (final var unit : compilationUnits) {
            reportAmbiguousModuleImports(unit);
        }

        if (compilerDiagnosticListener.getErrorCount() > 0) {
            return List.of();
        }

        // A list that can be emptied: generateCode lets go of the trees before the backend runs.
        return new ArrayList<>(compilationUnits.stream()
                .map(LambdaToMethodPhase::lambdaToMethod)
                .map(cu -> lower(cu, compilerContext))
                //.map(cu -> IRPhase.ir(compilerContext, cu))
                .toList());
    }

    /** A name that two module imports provide as different types is an error where it is used (JLS 7.5.5). */
    private void reportAmbiguousModuleImports(final CompilationUnit unit) {
        final var moduleImport = unit.getImportItems().stream()
                .filter(ImportItem::isModule)
                .findFirst()
                .orElse(null);
        if (moduleImport == null) {
            return;
        }
        for (final var message : unit.getStartImportScope().ambiguityMessages()) {
            compilerDiagnosticListener.report(new DefaultDiagnostic(
                    Diagnostic.Kind.ERROR,
                    message + " (import module, line " + moduleImport.getLineNumber() + ")",
                    unit.getFileObject(),
                    moduleImport.getLineNumber(),
                    moduleImport.getColumnNumber()
            ));
        }
    }

    private List<CompilationUnit> parseAndEnter(final List<? extends FileObject> files,
                                                final CompilerContextImpl compilerContext) {
        return parseFiles(files, compilerContext).stream()
                .map(it -> enterPhase(it, compilerContext))
                .toList();
    }

    private List<CompilationUnit> parseFiles(final List<? extends FileObject> files,
                                             final CompilerContextImpl compilerContext) {
        final var result = new ArrayList<CompilationUnit>();
        for (final var file : files) {
            final var unit = parseFile(file, compilerContext);
            if (unit != null) {
                result.add(unit);
            }
        }
        return result;
    }

    private CompilationUnit parseFile(final FileObject fileObject,
                                      final CompilerContextImpl compilerContext) {
        final var sourceParserOptional = compilerContext.getPluginRegistry()
                .getSourceParser(fileObject.getKind());

        if (sourceParserOptional.isPresent()) {
            final var parser = sourceParserOptional.get();
            return parser.parse(fileObject, compilerContext);
        } else {
            compilerDiagnosticListener.report(new DefaultDiagnostic(
                    Diagnostic.Kind.ERROR,
                    "No parser found to parse file",
                    fileObject
            ));
            return null;
        }
    }

    private List<CompilationUnit> runAnnotationProcessors(final CompilerContextImpl compilerContext,
                                                          final List<CompilationUnit> compilationUnits) {
        Set<TypeElement> classes = resolveClasses(compilationUnits);
        final var processors = findAnnotationProcessors(compilerContext);
        final var processingEnvironment = createProcessingEnvironment(compilerContext);
        final var filer = processingEnvironment.getFiler();

        processors.forEach(processor -> processor.init(processingEnvironment));
        final var processorStates = processors.stream()
                .map(processor -> createProcessorState(
                        processor,
                        compilerContext
                ))
                .toList();

        Set<String> generatedSourceFiles;
        List<CompilationUnit> roundResult;
        final List<CompilationUnit> generatedUnits = new ArrayList<>();

        do {
            processingEnvironment.round(classes, processorStates);
            generatedSourceFiles = filer.getGeneratedSourceFiles();

            if (!generatedSourceFiles.isEmpty()) {
                final var fileObjects = generatedSourceFiles.stream()
                        .map(fileName -> new PathFileObject(
                                new FileObject.Kind(".java", true),
                                Paths.get(fileName)
                        ))
                        .toList();

                roundResult = parseAndEnter(fileObjects, compilerContext);
                generatedUnits.addAll(roundResult);
                classes = resolveClasses(roundResult);
                filer.prepareForRound();
            }
        } while (!generatedSourceFiles.isEmpty());

        processingEnvironment.round(Set.of(), processorStates, true);

        return generatedUnits;
    }

    private JavacProcessingEnvironment createProcessingEnvironment(final CompilerContextImpl compilerContext) {
        final var symbolTable = compilerContext.getSymbolTable();
        final var elements = compilerContext.getElements();
        final var fileManager = compilerContext.getFileManager();
        final var javacElements = new JavacElements(compilerContext.getElements());
        final var types = new JavacTypes(compilerContext.getTypes());
        final var messager = new JavacMessager(compilerDiagnosticListener, elements);
        final var filer = new JavacFiler(symbolTable, elements, fileManager);
        final var options = compilerContext.getCompilerOptions();
        return new JavacProcessingEnvironment(messager, filer, javacElements, types, options);
    }

    private Set<TypeElement> resolveClasses(final List<CompilationUnit> compilationUnits) {
        return compilationUnits.stream()
                .flatMap(unit -> unit.getClasses().stream())
                .map(ClassDeclaration::getClassSymbol)
                .map(classSymbol -> (TypeElement) ElementWrapperFactory.wrap(classSymbol))
                .collect(Collectors.toSet());
    }

    private ProcessorState createProcessorState(final Processor processor,
                                                final CompilerContextImpl compilerContext) {
        final var loader = compilerContext.getClassElementLoader();
        final var annotations = processor.getSupportedAnnotationTypes().stream()
                .map(className -> loader.loadClass(null, className))
                .filter(Objects::nonNull)
                .map(ElementWrapperFactory::wrap)
                .map(clazz -> (TypeElement) clazz)
                .collect(Collectors.toSet());

        return new ProcessorState(processor, annotations);
    }

    private List<Processor> findAnnotationProcessors(final CompilerContextImpl compilerContext) {
        final var fileManager = compilerContext.getFileManager();
        final ClassLoader classLoader;

        if (fileManager.hasLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH)) {
            classLoader = fileManager.getClassLoader(StandardLocation.ANNOTATION_PROCESSOR_PATH);
            processorLoader = classLoader;
        } else {
            classLoader = fileManager.getClassLoader(StandardLocation.CLASS_PATH);
        }

        io.github.potjerodekool.nabu.compiler.ast.symbol.impl.AnnotationUtils
                .setAnnotationProcessorClassLoader(classLoader);

        return ServiceLoader.load(Processor.class, classLoader).stream()
                .map(ServiceLoader.Provider::get)
                .peek(processor -> compilerDiagnosticListener.report(new DefaultDiagnostic(
                        Diagnostic.Kind.NOTE,
                        String.format("Found annotation processor %s", processor.getClass().getName()),
                        null
                )))
                .toList();
    }

}

class DevNullByteCodeGeneratorListener implements ByteCodeGeneratorListener {
    static final DevNullByteCodeGeneratorListener INSTANCE = new DevNullByteCodeGeneratorListener();

    private DevNullByteCodeGeneratorListener() {
    }

    @Override
    public void generated(final FileObject sourceFile,
                          final PathFileObject classFile,
                          final String className) {

    }
}