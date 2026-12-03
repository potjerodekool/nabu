package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.model.Module;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ServiceRemoverTest {

    @TempDir
    Path dir;

    private Module module() throws Exception {
        Files.writeString(dir.resolve("module.toml"), "[module]\nname = \"m\"\nversion = \"1\"\n");
        return Parser.parseModule(dir.resolve("module.toml"));
    }

    private Path jar(final String name, final String... entries) throws Exception {
        final Path jar = dir.resolve(name);
        try (OutputStream file = Files.newOutputStream(jar); ZipOutputStream out = new ZipOutputStream(file)) {
            for (final String entry : entries) {
                out.putNextEntry(new ZipEntry(entry));
                out.write(entry.getBytes());
                out.closeEntry();
            }
        }
        return jar;
    }

    @Test
    void aJarWithTheServiceEntryIsCopiedWithoutItAndTheOthersStay() throws Exception {
        final Path has = jar("has.jar", "a/A.class", "META-INF/services/x.Provider", "META-INF/services/x.Other");
        final Path hasNot = jar("hasnot.jar", "b/B.class", "META-INF/services/x.Other");
        final List<Path> result = ServiceRemover.apply(module(), List.of(has, hasNot, dir.resolve("classes")), List.of("x.Provider"), dir.resolve("patched"));

        assertEquals(3, result.size());
        assertEquals(dir.resolve("patched").resolve("has.jar"), result.get(0));
        assertEquals(hasNot, result.get(1));
        assertEquals(dir.resolve("classes"), result.get(2));
        try (ZipFile zip = new ZipFile(result.get(0).toFile())) {
            assertNotNull(zip.getEntry("a/A.class"));
            assertNotNull(zip.getEntry("META-INF/services/x.Other"));
            assertNull(zip.getEntry("META-INF/services/x.Provider"));
        }
        try (ZipFile original = new ZipFile(has.toFile())) {
            assertNotNull(original.getEntry("META-INF/services/x.Provider"), "the original jar is not changed");
        }
    }

    @Test
    void withoutServicesTheClassPathIsTheSame() throws Exception {
        final List<Path> path = List.of(jar("a.jar", "META-INF/services/x.Provider"));
        assertSame(path, ServiceRemover.apply(module(), path, List.of(), dir.resolve("patched")));
    }
}
