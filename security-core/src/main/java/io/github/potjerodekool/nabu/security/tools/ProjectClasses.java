package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.tools.Parser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The compiled classes and the sources of the modules of a project, for a tool that analyses class files. A module that has sources and no
 * classes is <b>missing</b>: looking at the others and saying that there is nothing would be a silent pass.
 */
record ProjectClasses(List<Path> directories, List<Path> sources, List<String> missing) {

    /** Placeholders of a command: the class directories (one argument each), the source roots (one argument) and a file with the jars of nabu.lock. */
    static final String CLASSES = "{classes}";
    static final String SOURCES = "{sources}";
    static final String CLASSPATH = "{classpath-file}";
    /** A file that lists the native executables of the modules, one a line. */
    static final String EXECUTABLES = "{executables-file}";

    /** The native executables that are there: {@code target/nabu/native/<module>} of every module of the project. */
    static List<Path> executables(final Path projectRoot, final String tool) {
        final var projectFile = projectRoot.resolve("project.toml");
        if (!Files.isRegularFile(projectFile)) {
            throw new ToolException(tool + " needs the executables of the modules and there is no project.toml");
        }
        return Parser.parseProject(projectFile).modules().stream()
                .flatMap(m -> java.util.stream.Stream.of(m.name(), m.name() + ".exe").map(n -> m.directory().resolve("target/nabu/native").resolve(n)))
                .filter(Files::isRegularFile).map(p -> p.toAbsolutePath().normalize()).toList();
    }

    static ProjectClasses find(final Path projectRoot, final String tool) {
        final var projectFile = projectRoot.resolve("project.toml");
        if (!Files.isRegularFile(projectFile)) {
            throw new ToolException(tool + " needs the classes of the modules and there is no project.toml");
        }
        final var directories = new ArrayList<Path>();
        final var sources = new ArrayList<Path>();
        final var missing = new ArrayList<String>();
        for (final var module : Parser.parseProject(projectFile).modules()) {
            final var roots = module.sources().stream().map(root -> module.directory().resolve(root)).filter(Files::isDirectory).toList();
            if (roots.stream().noneMatch(root -> contains(root, ".java", ".nabu", ".kt"))) {
                continue;
            }
            sources.addAll(roots.stream().map(r -> r.toAbsolutePath().normalize()).toList());
            final var classes = module.directory().resolve("target/nabu/classes").toAbsolutePath().normalize();
            if (Files.isDirectory(classes) && contains(classes, ".class")) {
                directories.add(classes);
            } else {
                missing.add(module.name());
            }
        }
        return new ProjectClasses(directories, sources, missing);
    }

    private static boolean contains(final Path root, final String... suffixes) {
        try (var files = Files.walk(root)) {
            return files.map(f -> f.getFileName().toString()).anyMatch(n -> java.util.Arrays.stream(suffixes).anyMatch(n::endsWith));
        } catch (final IOException | UncheckedIOException e) {
            throw new ToolException("cannot look in " + root + ": " + e.getMessage());
        }
    }
}
