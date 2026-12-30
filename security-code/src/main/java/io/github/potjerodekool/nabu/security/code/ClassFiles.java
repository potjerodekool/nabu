package io.github.potjerodekool.nabu.security.code;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The classes of a module, read from its class files: what the code analysis looks at, whatever compiler made them. A file that cannot be read
 * is never skipped in silence: it is in {@link Result#incomplete()}, which makes the analysis INCOMPLETE.
 */
public final class ClassFiles {

    /** A class file of a module is not larger than this; a larger one is not read. */
    private static final long MAX_BYTES = 16 * 1024 * 1024;

    /**
     * @param classes    in the order of their files, so that two runs report in the same order
     * @param incomplete what could not be read and why; empty when everything was
     */
    public record Result(List<AnalyzedClass> classes, List<String> incomplete) {
    }

    private ClassFiles() {
    }

    /** @param directory the directory with the compiled classes of a module */
    public static Result read(final Path directory) {
        final var classes = new ArrayList<AnalyzedClass>();
        final var incomplete = new ArrayList<String>();
        if (!Files.isDirectory(directory)) {
            incomplete.add("there are no classes to analyse: " + directory + " is not a directory");
            return new Result(List.of(), List.copyOf(incomplete));
        }
        try (Stream<Path> files = Files.walk(directory)) {
            for (final Path file : files.filter(f -> f.getFileName().toString().endsWith(".class"))
                    .sorted(Comparator.comparing(f -> directory.relativize(f).toString().replace('\\', '/'))).toList()) {
                final var name = directory.relativize(file).toString().replace('\\', '/');
                if (name.endsWith("module-info.class") || name.endsWith("package-info.class")) {
                    continue; // no code
                }
                try {
                    if (Files.size(file) > MAX_BYTES) {
                        incomplete.add(name + " is larger than " + MAX_BYTES + " bytes and was not read");
                        continue;
                    }
                    final var node = new ClassNode();
                    new ClassReader(Files.readAllBytes(file)).accept(node, ClassReader.SKIP_FRAMES);
                    classes.add(new AnalyzedClass(node));
                } catch (final IOException | RuntimeException e) {
                    // ASM answers bytes that are no class file, or one of a newer Java, with a runtime exception
                    incomplete.add(name + " cannot be read: " + e);
                }
            }
        } catch (final IOException | java.io.UncheckedIOException e) {
            incomplete.add("the classes in " + directory + " cannot be listed: " + e.getMessage());
        }
        return new Result(List.copyOf(classes), List.copyOf(incomplete));
    }
}
