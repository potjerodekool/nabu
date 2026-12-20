package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig.ReflectEntry;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/**
 * The tests of a test runner (an executable with a JUnit Platform engine) are built into the executable. JUnit finds
 * the methods of a test class through reflection, so the classes that use its annotations are registered for it. A
 * native executable has no class path to scan, so the names of the test classes are a resource
 * ({@value #RESOURCE}), one per line, for the runner to select.
 *
 * @param testClasses  binary names of the classes JUnit reflects on: their constructors, methods and fields
 * @param instantiated binary names of the classes an annotation names ({@code @ExtendWith} and the like)
 * @param topLevel     the test classes a runner selects
 */
public record TestClasses(Set<String> testClasses, Set<String> instantiated, Set<String> topLevel) {

    public static final String RESOURCE = "META-INF/nabu/test-classes";

    private static final String ENGINE = "META-INF/services/org.junit.platform.engine.TestEngine";

    public static TestClasses scan(final List<Path> classPath) {
        final Set<String> testClasses = new TreeSet<>();
        final Set<String> instantiated = new TreeSet<>();
        final Set<String> topLevel = new TreeSet<>();
        if (classPath.stream().noneMatch(TestClasses::hasEngine)) {
            return new TestClasses(testClasses, instantiated, topLevel);
        }
        final Map<String, ClassNode> classes = new TreeMap<>();
        classPath.forEach(entry -> read(entry, classes));

        // Composed annotations: an annotation type annotated with one of JUnit is as good as that one.
        final Set<String> markers = new TreeSet<>();
        for (boolean changed = true; changed; ) {
            changed = false;
            for (final ClassNode node : classes.values()) {
                if ((node.access & Opcodes.ACC_ANNOTATION) != 0 && !markers.contains(node.name)
                        && annotations(node.visibleAnnotations).anyMatch(a -> isMarker(a, markers))) {
                    changed = markers.add(node.name);
                }
            }
        }
        for (final ClassNode node : classes.values()) {
            annotationsOf(node).forEach(a -> addClassValues(a.values, instantiated));
            if (isLibrary(node.name) || (node.access & Opcodes.ACC_ANNOTATION) != 0
                    || annotationsOf(node).noneMatch(a -> isMarker(a, markers))) {
                continue;
            }
            // test methods can be inherited from a superclass without annotations of its own
            for (ClassNode owner = node; owner != null; owner = classes.get(owner.superName)) {
                testClasses.add(owner.name.replace('/', '.'));
            }
            if (node.outerClass == null && node.name.indexOf('$') < 0
                    && (node.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) == 0) {
                topLevel.add(node.name.replace('/', '.'));
            }
        }
        // JUnit asks a provider or converter which annotation it takes by looking for its methods, inherited ones too
        for (final String name : List.copyOf(instantiated)) {
            for (ClassNode owner = classes.get(name.replace('.', '/')); owner != null;
                 owner = classes.get(owner.superName)) {
                instantiated.add(owner.name.replace('/', '.'));
            }
        }
        instantiated.removeIf(name -> !classes.containsKey(name.replace('.', '/')));
        return new TestClasses(testClasses, instantiated, topLevel);
    }

    /** What the runner reads through reflection: no configuration has to name it. */
    public List<ReflectEntry> reflectEntries() {
        final List<ReflectEntry> entries = new ArrayList<>();
        testClasses.forEach(name -> entries.add(
                new ReflectEntry(name, true, false, true, false, List.of(), List.of(), true, false)));
        instantiated.stream().filter(name -> !testClasses.contains(name)).forEach(name -> entries.add(
                new ReflectEntry(name, true, false, true, false, List.of(), List.of())));
        return entries;
    }

    /** The contents of {@link #RESOURCE}. */
    public byte[] resource() {
        return String.join("\n", topLevel).getBytes(StandardCharsets.UTF_8);
    }

    static boolean hasEngine(final Path entry) {
        if (Files.isDirectory(entry)) {
            return Files.isRegularFile(entry.resolve(ENGINE));
        }
        if (Files.isRegularFile(entry)) {
            try (ZipFile zip = new ZipFile(entry.toFile())) {
                return zip.getEntry(ENGINE) != null;
            } catch (final IOException e) {
                return false;
            }
        }
        return false;
    }

    private static boolean isLibrary(final String name) {
        return name.startsWith("org/junit/") || name.startsWith("org/opentest4j/")
                || name.startsWith("org/apiguardian/");
    }

    private static boolean isMarker(final AnnotationNode annotation, final Set<String> markers) {
        final String type = Type.getType(annotation.desc).getInternalName();
        return type.startsWith("org/junit/") || markers.contains(type);
    }

    private static Stream<AnnotationNode> annotations(final List<AnnotationNode> annotations) {
        return annotations == null ? Stream.empty() : annotations.stream();
    }

    /** The annotations on the class, its fields, its methods and their parameters. */
    private static Stream<AnnotationNode> annotationsOf(final ClassNode node) {
        final List<AnnotationNode> all = new ArrayList<>();
        annotations(node.visibleAnnotations).forEach(all::add);
        node.fields.forEach(f -> annotations(f.visibleAnnotations).forEach(all::add));
        node.methods.forEach(m -> {
            annotations(m.visibleAnnotations).forEach(all::add);
            if (m.visibleParameterAnnotations != null) {
                for (final var parameter : m.visibleParameterAnnotations) {
                    annotations(parameter).forEach(all::add);
                }
            }
        });
        return all.stream();
    }

    private static void addClassValues(final Object value, final Set<String> classes) {
        if (value instanceof Type type && type.getSort() == Type.OBJECT) {
            classes.add(type.getClassName());
        } else if (value instanceof List<?> list) {
            list.forEach(element -> addClassValues(element, classes));
        } else if (value instanceof AnnotationNode annotation) {
            addClassValues(annotation.values, classes);
        }
    }

    private static void read(final Path entry, final Map<String, ClassNode> classes) {
        try {
            if (Files.isDirectory(entry)) {
                final Path root = entry.toAbsolutePath().normalize();
                final List<Path> files;
                try (Stream<Path> walk = Files.walk(root)) {
                    files = walk.filter(f -> f.toString().endsWith(".class")).sorted().toList();
                }
                for (final Path found : files) {
                    final Path file = found.normalize();
                    if (file.startsWith(root)) {
                        add(Files.readAllBytes(file), classes);
                    }
                }
            } else if (Files.isRegularFile(entry)) {
                try (ZipFile zip = new ZipFile(entry.toFile())) {
                    for (final var element : zip.stream()
                            .filter(e -> e.getName().endsWith(".class") && !e.getName().startsWith("META-INF/"))
                            .toList()) {
                        try (InputStream in = zip.getInputStream(element)) {
                            add(in.readAllBytes(), classes);
                        }
                    }
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void add(final byte[] classFile, final Map<String, ClassNode> classes) {
        final ClassNode node = new ClassNode();
        new ClassReader(classFile).accept(node, ClassReader.SKIP_CODE);
        classes.putIfAbsent(node.name, node);
    }
}
