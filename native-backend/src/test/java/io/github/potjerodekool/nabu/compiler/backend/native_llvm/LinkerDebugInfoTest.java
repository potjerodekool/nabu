package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.CompileOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Debug info is off by default: the C runtime is only compiled with {@code -g} when it is switched on. The line
 * tables of the compiled program itself come from the backend's object files and are not affected by this flag.
 */
class LinkerDebugInfoTest {

    private static List<String> command(final String triple, final boolean debugInfo) throws Exception {
        return Linker.buildCommand(List.of(Path.of("a.o")), Path.of("a"), triple,
                CompileOptions.GcStrategy.BOEHM, List.of(Path.of("rt.o")), debugInfo);
    }

    @Test
    void noDebugFlagWithoutDebugInfo() throws Exception {
        assertFalse(command("x86_64-pc-linux-gnu", false).contains("-g"),
                command("x86_64-pc-linux-gnu", false).toString());
        assertFalse(command("x86_64-w64-windows-gnu", false).contains("-g"),
                command("x86_64-w64-windows-gnu", false).toString());
        assertFalse(command("arm64-apple-macosx", false).contains("-g"),
                command("arm64-apple-macosx", false).toString());
    }

    @Test
    void debugFlagWithDebugInfo() throws Exception {
        assertTrue(command("x86_64-pc-linux-gnu", true).contains("-g"));
        assertTrue(command("arm64-apple-macosx", true).contains("-g"));
        assertTrue(command("x86_64-w64-windows-gnu", true).contains("-g"));
        assertTrue(command("x86_64-w64-windows-gnu", true).contains("-gdwarf-4"));
    }

    /** macOS: the paths of the object files in the executable are relative to the output directory, only with debug information. */
    @Test
    void theAppleLinkerLeavesTheOutputDirectoryOut() throws Exception {
        final var directory = Path.of("a.o").toAbsolutePath().getParent() + "/";
        final var debug = command("arm64-apple-macosx", true);
        final int at = debug.indexOf("-oso_prefix");
        assertTrue(at > 0 && directory.equals(debug.get(at + 2)), debug.toString());
        assertFalse(command("arm64-apple-macosx", false).contains("-oso_prefix"));
        assertFalse(command("x86_64-pc-linux-gnu", true).contains("-oso_prefix"));
    }

    /** macOS: the objects of the runtime go under the output directory too, so that the place of the cache is not in the executable. */
    @Test
    void theRuntimeObjectsAreCopiedNextToTheProgram(@TempDir final Path directory) throws Exception {
        final var cached = Files.writeString(Files.createDirectories(directory.resolve("cache")).resolve("rt.o"), "object");
        final var program = Files.createDirectories(directory.resolve("out"));
        final var copies = Linker.besideTheProgram(List.of(cached), program);
        assertEquals(List.of(program.resolve("nabu-runtime").resolve("rt.o")), copies);
        assertEquals("object", Files.readString(copies.get(0)));
    }

    @Test
    void aPathThatLooksLikeAnOptionIsNotReadAsOne() throws Exception {
        for (final String name : List.of("-fuse-ld=x.o", "@options.o")) {
            for (final String triple : List.of("x86_64-pc-linux-gnu", "x86_64-w64-windows-gnu", "arm64-apple-macosx")) {
                final var command = Linker.buildCommand(List.of(Path.of(name)), Path.of("a"), triple, CompileOptions.GcStrategy.BOEHM, List.of(Path.of(name)), false);
                assertFalse(command.contains(name), command.toString());
                assertTrue(command.contains(Path.of(name).toAbsolutePath().toString()), command.toString());
            }
        }
    }
}
