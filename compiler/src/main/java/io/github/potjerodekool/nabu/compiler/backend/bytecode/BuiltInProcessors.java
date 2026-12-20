package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * Annotation processors and compiler plugins on the class path are built into the executable (a javac), and so are
 * the test engines of a test runner (see {@link TestClasses}). No configuration describes what they need, so two things are taken as a whole: the resources of their class-path
 * entry (templates, version files) and a proxy per annotation type of the class path, which
 * {@code Element.getAnnotation} returns.
 *
 * @param resources   resource path → contents per class-path entry
 * @param annotations binary names of the annotation types; empty without processors, plugins and engines
 */
public record BuiltInProcessors(Map<String, List<byte[]>> resources, Set<String> annotations) {

    private static final List<String> SERVICES = List.of(
            "META-INF/services/javax.annotation.processing.Processor",
            "META-INF/services/com.sun.source.util.Plugin",
            "META-INF/services/org.junit.platform.engine.TestEngine");

    /** JDK annotations a processor can ask an element for. */
    private static final List<String> JDK_ANNOTATIONS = List.of(
            "java.lang.Deprecated", "java.lang.FunctionalInterface", "java.lang.annotation.Documented",
            "java.lang.annotation.Inherited", "java.lang.annotation.Repeatable",
            "java.lang.annotation.Retention", "java.lang.annotation.Target");

    public static BuiltInProcessors scan(final List<Path> classPath) {
        final Map<String, List<byte[]>> resources = new TreeMap<>();
        final Set<String> annotations = new LinkedHashSet<>();
        boolean any = false;
        for (final Path entry : classPath) {
            if (Files.isDirectory(entry)) {
                any |= SERVICES.stream().anyMatch(service -> Files.isRegularFile(entry.resolve(service)));
            } else if (Files.isRegularFile(entry)) {
                try (ZipFile zip = new ZipFile(entry.toFile())) {
                    any |= SERVICES.stream().anyMatch(service -> zip.getEntry(service) != null);
                } catch (final IOException e) {
                    // not a jar: nothing to build in
                }
            }
        }
        if (any) {
            for (final Path entry : classPath) {
                read(entry, resources, annotations);
            }
            annotations.addAll(JDK_ANNOTATIONS);
        }
        return new BuiltInProcessors(resources, annotations);
    }

    private static void read(final Path entry, final Map<String, List<byte[]>> resources,
                             final Set<String> annotations) {
        try {
            if (Files.isDirectory(entry)) {
                final boolean tool = SERVICES.stream()
                        .anyMatch(service -> Files.isRegularFile(entry.resolve(service)));
                final Path root = entry.toAbsolutePath().normalize();
                final List<Path> files;
                try (Stream<Path> walk = Files.walk(root)) {
                    files = walk.filter(Files::isRegularFile).sorted().toList();
                }
                for (final Path found : files) {
                    final Path file = found.normalize();
                    if (!file.startsWith(root)) {
                        continue;
                    }
                    final String name = root.relativize(file).toString().replace('\\', '/');
                    if (name.endsWith(".class")) {
                        addAnnotation(Files.readAllBytes(file), annotations);
                    } else if (tool && isResource(name)) {
                        resources.computeIfAbsent(name, k -> new ArrayList<>()).add(Files.readAllBytes(file));
                    }
                }
            } else if (Files.isRegularFile(entry)) {
                try (ZipFile zip = new ZipFile(entry.toFile())) {
                    final boolean tool = SERVICES.stream().anyMatch(service -> zip.getEntry(service) != null);
                    for (final var element : zip.stream().filter(e -> !e.isDirectory()).toList()) {
                        final String name = element.getName();
                        final boolean isClass = name.endsWith(".class");
                        if (isClass && !name.startsWith("META-INF/") || tool && isResource(name)) {
                            try (InputStream in = zip.getInputStream(element)) {
                                if (isClass) {
                                    addAnnotation(in.readAllBytes(), annotations);
                                } else {
                                    resources.computeIfAbsent(name, k -> new ArrayList<>()).add(in.readAllBytes());
                                }
                            }
                        }
                    }
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isResource(final String name) {
        return !name.endsWith(".class") && !name.endsWith(".java") && !name.startsWith("META-INF/maven/")
                && !"META-INF/MANIFEST.MF".equals(name);
    }

    private static void addAnnotation(final byte[] classFile, final Set<String> annotations) {
        final ClassReader reader = new ClassReader(classFile);
        if ((reader.getAccess() & Opcodes.ACC_ANNOTATION) != 0) {
            annotations.add(reader.getClassName().replace('/', '.'));
        }
    }
}
