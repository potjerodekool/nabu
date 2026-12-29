package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.compiler.backend.native_llvm.gc.BoehmGarbageCollector;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** -Dnabu.gc.vendored=true: the collector from runtime/bdwgc instead of the libgc of the machine. */
class VendoredCollectorTest {

    private static Path runtime() {
        for (final String candidate : List.of("../runtime", "runtime")) {
            if (Files.isDirectory(Path.of(candidate, "bdwgc"))) {
                return Path.of(candidate);
            }
        }
        throw new AssertionError("runtime/bdwgc not found");
    }

    @Test
    void theFlagSwitchesTheCompileAndLinkFlags() {
        final var collector = new BoehmGarbageCollector();
        System.setProperty("nabu.gc.vendored", "false");
        assertFalse(collector.compileFlags().contains("-DNABU_VENDORED_GC"));
        assertTrue(collector.linkFlags().stream().anyMatch(flag -> flag.equals("-lgc") || flag.endsWith("libgc.a")));
        System.setProperty("nabu.gc.vendored", "true");
        try {
            assertTrue(collector.compileFlags().contains("-DNABU_VENDORED_GC"));
            assertFalse(collector.linkFlags().stream().anyMatch(flag -> flag.equals("-lgc") || flag.endsWith("libgc.a")), collector.linkFlags().toString());
        } finally {
            System.clearProperty("nabu.gc.vendored");
        }
    }

    @Test
    void theListOfTheSourcesIsComplete() throws Exception {
        final Path bdwgc = runtime().resolve("bdwgc");
        final var listed = Files.readAllLines(bdwgc.resolve("FILES")).stream().filter(line -> !line.isBlank()).sorted().toList();
        final List<String> found;
        try (Stream<Path> walk = Files.walk(bdwgc)) {
            found = walk.filter(Files::isRegularFile)
                    .map(file -> bdwgc.relativize(file).toString().replace('\\', '/'))
                    .filter(name -> !name.equals("FILES"))
                    .sorted().collect(Collectors.toList());
        }
        assertEquals(found, listed, "runtime/bdwgc/FILES lists the files that the jar carries (run: cd runtime/bdwgc; find . -type f ! -name FILES | sed 's#^./##' | LC_ALL=C sort > FILES)");
        assertTrue(Files.isRegularFile(runtime().resolve("gc_bdwgc.c")));
    }

    @Test
    void everyChangeToTheCollectorSourcesIsInTheNotice() throws Exception {
        final Path bdwgc = runtime().resolve("bdwgc");
        final String notice = Files.readString(bdwgc.resolve("NOTICE.txt"));
        assertTrue(notice.contains("8.2.12"), notice);
        try (Stream<Path> walk = Files.walk(bdwgc)) {
            for (final Path file : walk.filter(Files::isRegularFile).filter(f -> f.toString().endsWith(".c") || f.toString().endsWith(".h")).toList()) {
                if (Files.readString(file).contains("NABU PATCH")) {
                    final String name = file.getFileName().toString();
                    assertTrue(notice.contains(name), name + " has a NABU PATCH and is not in NOTICE.txt");
                }
            }
        }
    }
}
