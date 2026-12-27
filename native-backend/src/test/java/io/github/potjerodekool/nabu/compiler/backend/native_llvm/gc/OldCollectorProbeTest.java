package io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** The libgc of a machine that cannot take the runtime is told apart from one that can, and from none at all. */
@EnabledOnOs(OS.LINUX)
class OldCollectorProbeTest {

    @Test
    void onlyALibraryWithoutSetStackbottomIsTooOld(@TempDir final Path dir) throws Exception {
        assertTrue(BoehmGarbageCollector.tooOld("gcc", library(dir, "old", "void GC_init(void) {}")));
        assertFalse(BoehmGarbageCollector.tooOld("gcc", library(dir, "current", "void GC_init(void) {} void GC_set_stackbottom(void) {}")));
        assertFalse(BoehmGarbageCollector.tooOld("gcc", "-lnabu_no_such_library"));
    }

    /** A static library of that C. */
    private static String library(final Path dir, final String name, final String code) throws Exception {
        final Path source = Files.writeString(dir.resolve(name + ".c"), code);
        final Path object = dir.resolve(name + ".o");
        final Path archive = dir.resolve("lib" + name + ".a");
        run("gcc", "-c", source.toString(), "-o", object.toString());
        run("ar", "rcs", archive.toString(), object.toString());
        return archive.toString();
    }

    private static void run(final String... command) throws Exception {
        assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor(), String.join(" ", command));
    }
}
