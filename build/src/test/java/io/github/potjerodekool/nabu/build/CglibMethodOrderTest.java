package io.github.potjerodekool.nabu.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.cglib.core.CollectionUtils;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CglibMethodOrderTest {

    /** Shaped like the constructor of FastClassEmitter: three lists, each filtered once. */
    public static class Emitter implements Supplier<String> {

        private final String seen;

        public Emitter() {
            final List<String> visible = new ArrayList<>(List.of("c", "a", "b"));
            CollectionUtils.filter(visible);
            final List<String> methods = new ArrayList<>(List.of("z", "x", "y"));
            CollectionUtils.filter(methods);
            final List<String> constructors = new ArrayList<>(List.of("2", "1"));
            CollectionUtils.filter(constructors);
            seen = visible + " " + methods + " " + constructors;
        }

        @Override
        public String get() {
            return seen;
        }
    }

    private static byte[] bytes(final Class<?> type) throws Exception {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    @Test
    void theListsAreSortedAfterTheSecondAndThirdFilter() throws Exception {
        final byte[] patched = CglibMethodOrder.sortFiltered(bytes(Emitter.class));

        final var loader = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() {
                return defineClass(Emitter.class.getName(), patched, 0, patched.length);
            }
        };
        @SuppressWarnings("unchecked") final Supplier<String> emitter = (Supplier<String>) loader.define().getConstructor().newInstance();

        assertEquals("[c, a, b] [x, y, z] [1, 2]", emitter.get());
    }

    @Test
    void aClassThatDoesNotLookAsExpectedIsLeftAlone(@TempDir final Path directory) throws Exception {
        assertNull(CglibMethodOrder.sortFiltered(bytes(CglibMethodOrderTest.class)));
        assertEquals(CglibMethodOrder.Result.ABSENT, CglibMethodOrder.patch(List.of(directory, directory.resolve("missing.jar")), directory));
    }

    @Test
    void aJarTellsWhetherItsClassWasRecognized(@TempDir final Path directory) throws Exception {
        final var recognized = jar(directory.resolve("good.jar"), bytes(Emitter.class));
        final var other = jar(directory.resolve("other.jar"), bytes(CglibMethodOrderTest.class));

        assertEquals(CglibMethodOrder.Result.PATCHED, CglibMethodOrder.patch(List.of(recognized), directory.resolve("patch")));
        assertTrue(Files.isRegularFile(directory.resolve("patch").resolve(CglibMethodOrder.EMITTER)));
        assertEquals(CglibMethodOrder.Result.NOT_RECOGNIZED, CglibMethodOrder.patch(List.of(other), directory.resolve("no-patch")));
        assertFalse(Files.exists(directory.resolve("no-patch")));
    }

    private static Path jar(final Path file, final byte[] emitter) throws Exception {
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry(CglibMethodOrder.EMITTER));
            out.write(emitter);
        }
        return file;
    }
}
