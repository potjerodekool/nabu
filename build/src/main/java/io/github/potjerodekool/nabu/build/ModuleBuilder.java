package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.compiler.NabuCompiler;
import io.github.potjerodekool.nabu.tools.CompilerOption;
import io.github.potjerodekool.nabu.tools.CompilerOptions;
import io.github.potjerodekool.nabu.tools.diagnostic.Diagnostic;
import io.github.potjerodekool.tools.model.CopySet;
import io.github.potjerodekool.tools.model.Module;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Builds one module: compiles its sources into {@code <module>/target/nabu/classes}, copies the resources and packs
 * {@code <module>/target/nabu/<name>-<version>.jar}. (Not target/classes: next to Maven or Gradle, which use that, the two must not
 * overwrite each other.).
 *
 * <p>{@code .java} files go to the compiler of the JDK that runs the build ({@code javac}, as the JDK does without a build tool),
 * {@code .nabu} files to the Nabu compiler. A module can have both: the Nabu compiler then compiles both, as in the petstore. The class path is given: this class does not
 * look for dependencies.
 */
public final class ModuleBuilder {

    /**
     * @param processorPath the jars with the annotation processors (and what they need); empty: no annotation processing
     * @param release the Java release the module is compiled for ({@code --release}); null: the minimum of the {@code [java]} table
     *                of the module, or the JDK that runs the build when there is none
     */
    /**
     * @param pluginPath the compiler plugins and their libraries ({@code --plugin-path}); a module with plugins is compiled by the Nabu compiler, also when it has
     *                   only Java sources, because javac cannot run them
     */
    public record Options(Integer release, List<Path> processorPath, List<Path> generatedSources, List<Path> pluginPath) {
        public Options(final Integer release) {
            this(release, List.of());
        }

        public Options(final Integer release, final List<Path> processorPath) {
            this(release, processorPath, List.of());
        }

        public Options(final Integer release, final List<Path> processorPath, final List<Path> generatedSources) {
            this(release, processorPath, generatedSources, List.of());
        }

        public static Options defaults() {
            return new Options(null, List.of(), List.of(), List.of());
        }
    }

    /**
     * @param messages warnings and notes of the compiler, one line each
     */
    public record Result(Path classes, Path jar, String language, int sourceFiles, List<String> messages) {
    }

    public Result build(final Module module, final List<Path> classpath, final Options options) {
        final Path moduleDirectory = module.directory();
        final List<Path> sourceRoots = new ArrayList<>(existing(moduleDirectory, module.sources()));
        sourceRoots.addAll(options.generatedSources());
        final Sources found = scan(module, sourceRoots);
        final List<Path> java = found.java();
        final List<Path> nabu = found.nabu();
        if (!nabu.isEmpty() && java.stream().anyMatch(ModuleBuilder::isModuleDescriptor)) {
            throw new BuildException(module.name() + ": module-info.java is supported in a module with only Java sources");
        }
        if (java.isEmpty() && nabu.isEmpty()) {
            throw new BuildException(module.name() + " has no .java or .nabu sources (looked in " + module.sources() + " below "
                    + moduleDirectory + ")");
        }

        final Path classes = moduleDirectory.resolve("target").resolve("nabu").resolve("classes").toAbsolutePath().normalize();
        clean(module, classes);

        final int release = options.release() != null ? options.release()
                : module.jdk() != null ? module.jdk().minimalVersion() : Runtime.version().feature();
        checkProcessors(module.name(), options.processorPath());
        checkPlugins(module.name(), options.pluginPath());
        final List<String> messages = new ArrayList<>();
        final String language;
        if (nabu.isEmpty() && options.pluginPath().isEmpty()) {
            language = "java";
            compileJava(module, java, classpath, options.processorPath(), classes, release, messages);
        } else {
            // with both languages the Nabu compiler compiles both (as for the petstore): Java that uses Nabu and Nabu that uses Java. With compiler
            // plugins it compiles Java alone too: only the Nabu compiler runs them
            language = nabu.isEmpty() ? "java" : java.isEmpty() ? "nabu" : "mixed";
            compileNabu(module, sourceRoots, classpath, options.processorPath(), options.pluginPath(), classes, release, messages, !java.isEmpty());
        }

        copyResources(module, existing(moduleDirectory, module.resources()), classes);
        copySets(module, classes);

        if (module.mainClass() != null && !Files.isRegularFile(classes.resolve(module.mainClass().replace('.', '/') + ".class"))) {
            throw new BuildException(module.name() + ": the main class " + module.mainClass() + " was not built (no "
                    + module.mainClass().replace('.', '/') + ".class in " + classes + ")");
        }
        final Path jar = classes.getParent().resolve(module.name() + "-" + module.version() + ".jar");
        JarWriter.write(classes, jar, module.mainClass(), module.name(), module.version());
        return new Result(classes, jar, language, java.size() + nabu.size(), List.copyOf(messages));
    }

    /** An annotation processor is a class in a jar, and a native executable cannot load one: say that, not what javac says when it fails to. */
    static void checkProcessors(final String module, final List<Path> processorPath) {
        if (!processorPath.isEmpty() && System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
            throw new BuildException(module + ": annotation processors cannot run in a nabu that is a native executable; "
                    + "build this module with the nabu that runs on a JDK");
        }
    }

    /** A compiler plugin is a class in a jar, as an annotation processor is: a native executable cannot load one. */
    static void checkPlugins(final String module, final List<Path> pluginPath) {
        if (!pluginPath.isEmpty() && System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
            throw new BuildException(module + ": compiler plugins cannot run in a nabu that is a native executable; "
                    + "build this module with the nabu that runs on a JDK");
        }
    }

    private record Sources(List<Path> java, List<Path> nabu) {
    }

    private static Sources scan(final Module module, final List<Path> sourceRoots) {
        final List<Path> java = new ArrayList<>();
        final List<Path> nabu = new ArrayList<>();
        for (final Path root : sourceRoots) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile).sorted().forEach(file -> {
                    final String name = file.getFileName().toString();
                    if (name.endsWith(".java")) {
                        java.add(file);
                    } else if (name.endsWith(".nabu")) {
                        nabu.add(file);
                    }
                });
            } catch (final IOException e) {
                throw new BuildException(module.name() + ": cannot read " + root + ": " + e.getMessage(), e);
            }
        }
        return new Sources(java, nabu);
    }

    /**
     * Compiles the test sources of the module into {@code target/nabu/test-classes}, with the test resources.
     *
     * @param classpath the test class path: the module itself, its dependencies of every scope
     * @return the directory with the classes and the messages of the compiler; null when the module has no test sources
     */
    public Result buildTests(final Module module, final List<Path> classpath, final Options options) {
        final List<Path> roots = existing(module.directory(), module.testSources());
        final Sources found = scan(module, roots);
        if (found.java().isEmpty() && found.nabu().isEmpty()) {
            return null;
        }
        final Path classes = module.directory().resolve("target").resolve("nabu").resolve("test-classes").toAbsolutePath().normalize();
        clean(module, classes);
        final int release = options.release() != null ? options.release()
                : module.jdk() != null ? module.jdk().minimalVersion() : Runtime.version().feature();
        checkProcessors(module.name(), options.processorPath());
        checkPlugins(module.name(), options.pluginPath());
        final List<String> messages = new ArrayList<>();
        final String language;
        if (found.nabu().isEmpty() && options.pluginPath().isEmpty()) {
            language = "java";
            compileJava(module, found.java(), classpath, options.processorPath(), classes, release, messages);
        } else {
            language = found.nabu().isEmpty() ? "java" : found.java().isEmpty() ? "nabu" : "mixed";
            compileNabu(module, roots, classpath, List.of(), options.pluginPath(), classes, release, messages, !found.java().isEmpty());
        }
        copyResources(module, existing(module.directory(), module.testResources()), classes);
        return new Result(classes, null, language, found.java().size() + found.nabu().size(), List.copyOf(messages));
    }

    private static boolean isModuleDescriptor(final Path source) {
        return source.getFileName().toString().equals("module-info.java");
    }

    private static List<Path> existing(final Path base, final List<String> directories) {
        final List<Path> result = new ArrayList<>();
        for (final String directory : directories) {
            final Path path = base.resolve(directory).toAbsolutePath().normalize();
            if (Files.isDirectory(path)) {
                result.add(path);
            }
        }
        return result;
    }

    private static void deleteTree(final Module module, final Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            if (!directory.startsWith(module.directory().toAbsolutePath().normalize())) {
                throw new BuildException("will not clean " + directory + ": it is not in the module");
            }
            try (Stream<Path> walk = Files.walk(directory)) {
                for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(p);
                }
            }
        }
    }

    /** What is in target/nabu/classes from an earlier build must not end up in this one. */
    private static void clean(final Module module, final Path classes) {
        try {
            if (Files.isDirectory(classes)) {
                if (!classes.startsWith(module.directory().toAbsolutePath().normalize())) {
                    throw new BuildException("will not clean " + classes + ": it is not in the module");
                }
                try (Stream<Path> walk = Files.walk(classes)) {
                    for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        if (!p.equals(classes)) {
                            Files.delete(p);
                        }
                    }
                }
            }
            Files.createDirectories(classes);
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot prepare " + classes + ": " + e.getMessage(), e);
        }
    }

    /** Compiles Java sources that something generated (Spring AOT) with {@code javac}, with no annotation processing, into {@code classes}. */
    static void compileGenerated(final Module module, final List<Path> sources, final List<Path> classpath, final Path classes, final int release,
                                 final List<String> messages) {
        try {
            Files.createDirectories(classes);
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot create " + classes + ": " + e.getMessage(), e);
        }
        compileJava(module, sources, classpath, List.of(), classes, release, messages);
    }

    private static void compileJava(final Module module, final List<Path> sources, final List<Path> classpath, final List<Path> processorPath,
                                    final Path classes, final int release, final List<String> messages) {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new BuildException("there is no Java compiler: run the build with a JDK, not a JRE");
        }
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean ok;
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            final javax.tools.JavaFileManager manager = new ProcessorLoaderFileManager(files, processorPath);
            files.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classes.toFile()));
            final var split = ModulePath.split(sources.stream().filter(ModuleBuilder::isModuleDescriptor).findFirst().orElse(null), classpath);
            files.setLocation(StandardLocation.CLASS_PATH, split.classpath().stream().map(Path::toFile).toList());
            if (!split.modulePath().isEmpty()) {
                files.setLocation(StandardLocation.MODULE_PATH, split.modulePath().stream().map(Path::toFile).toList());
            }
            // annotation processors run only when the module names them ([annotation-processors]): they are not looked for on the class path,
            // and what a JDK does without -proc depends on its version
            final List<String> arguments = new ArrayList<>(List.of("-encoding", "UTF-8", "--release", String.valueOf(release), "-Xlint:-options"));
            if (processorPath.isEmpty()) {
                arguments.add("-proc:none");
            } else {
                final Path generated = classes.getParent().resolve("generated-sources");
                deleteTree(module, generated);
                Files.createDirectories(generated);
                files.setLocation(StandardLocation.ANNOTATION_PROCESSOR_PATH, processorPath.stream().map(Path::toFile).toList());
                files.setLocation(StandardLocation.SOURCE_OUTPUT, List.of(generated.toFile()));
                arguments.add("-proc:full");
            }
            final Iterable<? extends JavaFileObject> units = files.getJavaFileObjectsFromPaths(sources);
            ok = compiler.getTask(null, manager, diagnostics, arguments, null, units).call();
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": " + e.getMessage(), e);
        } catch (final IllegalArgumentException e) {
            throw new BuildException(module.name() + ": " + e.getMessage(), e);
        }

        final List<String> errors = new ArrayList<>();
        for (final javax.tools.Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            final String where = d.getSource() == null ? "" : relative(module, d.getSource().getName())
                    + (d.getLineNumber() > 0 ? ":" + d.getLineNumber() : "") + ": ";
            final String line = where + d.getKind().name().toLowerCase(Locale.ROOT).replace("mandatory_warning", "warning") + ": "
                    + d.getMessage(Locale.ROOT).lines().findFirst().orElse("");
            if (d.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                errors.add(line);
            } else {
                messages.add(line);
            }
        }
        if (!ok || !errors.isEmpty()) {
            throw new BuildException(module.name() + ": " + errors.size() + " error" + (errors.size() == 1 ? "" : "s") + " in the Java sources:\n  "
                    + String.join("\n  ", errors.subList(0, Math.min(errors.size(), 50))) + (errors.size() > 50 ? "\n  ..." : ""));
        }
    }

    private static final Object NABU_COMPILER = new Object();

    private static void compileNabu(final Module module, final List<Path> sourceRoots, final List<Path> classpath, final List<Path> processorPath,
                                    final List<Path> pluginPath, final Path classes,
                                    final int release, final List<String> messages, final boolean withJava) {
        final List<String> errors = new ArrayList<>();
        final NabuCompiler compiler = new NabuCompiler();
        compiler.setListener(diagnostic -> {
            final String file = diagnostic.getFileObject() == null ? "" : relative(module, diagnostic.getFileObject().getFileName())
                    + (diagnostic.getLineNumber() != null ? ":" + diagnostic.getLineNumber() : "") + ": ";
            final String line = file + diagnostic.getKind().name().toLowerCase(Locale.ROOT) + ": " + diagnostic.getMessage(Locale.ROOT);
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                errors.add(line);
            } else {
                messages.add(line);
            }
        });
        final CompilerOptions.CompilerOptionsBuilder builder = new CompilerOptions.CompilerOptionsBuilder()
                .option(CompilerOption.CLASS_PATH, String.join(File.pathSeparator, classpath.stream().map(p -> p.toAbsolutePath().toString()).toList()))
                .option(CompilerOption.SOURCE_PATH, String.join(File.pathSeparator, sourceRoots.stream().map(Path::toString).toList()))
                .option(CompilerOption.CLASS_OUTPUT, classes.toString())
                .option(CompilerOption.SOURCE_OUTPUT, classes.toString())
                .option(CompilerOption.INCREMENTAL, "false")
                .option(CompilerOption.RELEASE, String.valueOf(release))
                .option(CompilerOption.COMPILE_LANGUAGE_SUPPORT, String.valueOf(withJava));
        if (!processorPath.isEmpty()) {
            // what the processors write is source, as with javac: next to the classes, not in them (and so not in the jar)
            final Path generated = classes.getParent().resolve("generated-sources");
            try {
                deleteTree(module, generated);
                Files.createDirectories(generated);
            } catch (final IOException e) {
                throw new BuildException(module.name() + ": cannot prepare " + generated + ": " + e.getMessage(), e);
            }
            builder.option(CompilerOption.SOURCE_OUTPUT, generated.toString());
            builder.option(CompilerOption.ANNOTATION_PROCESSOR_PATH, String.join(File.pathSeparator, processorPath.stream().map(p -> p.toAbsolutePath().toString()).toList()));
        }
        if (!pluginPath.isEmpty()) {
            builder.option(CompilerOption.PLUGIN_PATH, String.join(File.pathSeparator, pluginPath.stream().map(p -> p.toAbsolutePath().toString()).toList()));
        }
        final CompilerOptions options = builder.build();
        final int code;
        try {
            // the Nabu compiler is not known to be safe to run twice at the same time (javac is): one module at a time
            synchronized (NABU_COMPILER) {
                code = compiler.compile(options);
            }
        } catch (final RuntimeException e) {
            throw new BuildException(module.name() + ": the Nabu compiler failed: " + e.getMessage(), e);
        }
        if (code != 0 || !errors.isEmpty()) {
            throw new BuildException(module.name() + ": " + (errors.isEmpty() ? "the Nabu compiler failed (exit code " + code + ")"
                    : errors.size() + " error" + (errors.size() == 1 ? "" : "s") + " in the Nabu sources:\n  " + String.join("\n  ", errors)));
        }
    }

    /** The files of the {@code [[copy]]} entries; an entry whose directory or files are missing is a mistake and stops the build. */
    static void copySets(final Module module, final Path classes) {
        for (final CopySet set : module.copies()) {
            final List<Path> files = copied(module, set);
            final Path from = module.directory().resolve(set.from()).toAbsolutePath().normalize();
            for (final Path file : files) {
                final Path target = classes.resolve(set.into()).resolve(from.relativize(file).toString()).normalize();
                if (!target.startsWith(classes)) {
                    throw new BuildException(module.name() + ": the file " + file + " would end up outside the classes");
                }
                try {
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (final IOException e) {
                    throw new BuildException(module.name() + ": cannot copy " + file + ": " + e.getMessage(), e);
                }
            }
        }
    }

    /** The files that a {@code [[copy]]} entry names, in a fixed order. */
    static List<Path> copied(final Module module, final CopySet set) {
        final Path from = module.directory().resolve(set.from()).toAbsolutePath().normalize();
        if (!Files.isDirectory(from)) {
            throw new BuildException(module.name() + ": copy.from " + set.from() + " is not a directory");
        }
        final var matchers = set.include().stream().map(p -> from.getFileSystem().getPathMatcher("glob:" + p)).toList();
        try (Stream<Path> walk = Files.walk(from)) {
            final List<Path> files = walk.filter(Files::isRegularFile)
                    .filter(f -> set.include().contains("**") || matchers.stream().anyMatch(m -> m.matches(from.relativize(f))))
                    .sorted().toList();
            if (files.isEmpty()) {
                throw new BuildException(module.name() + ": copy.include " + set.include() + " matches nothing in " + set.from());
            }
            return files;
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot read " + set.from() + ": " + e.getMessage(), e);
        }
    }

    private static void copyResources(final Module module, final List<Path> roots, final Path classes) {
        for (final Path root : roots) {
            try (Stream<Path> walk = Files.walk(root)) {
                for (final Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                    final Path target = classes.resolve(root.relativize(file).toString()).normalize();
                    if (!target.startsWith(classes)) {
                        throw new BuildException(module.name() + ": the resource " + file + " would end up outside the classes");
                    }
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (final IOException e) {
                throw new BuildException(module.name() + ": cannot copy the resources of " + root + ": " + e.getMessage(), e);
            }
        }
    }

    private static String relative(final Module module, final String file) {
        try {
            final Path base = module.directory().toAbsolutePath().normalize();
            final Path path = Path.of(file).toAbsolutePath().normalize();
            return path.startsWith(base) ? base.relativize(path).toString().replace('\\', '/') : file;
        } catch (final RuntimeException e) {
            return file;
        }
    }
}
