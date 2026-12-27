package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class BuildRecordTest {

    @Test
    void theRecordStandsNextToTheExecutable() {
        assertEquals(Path.of("out", "app.build.json"), BuildRecord.file(Path.of("out", "app.exe")));
        assertEquals(Path.of("out", "app.build.json"), BuildRecord.file(Path.of("out", "app")));
    }

    @Test
    void theRecordGoesAlongWithACopyThatWasChanged(@TempDir final Path directory) throws Exception {
        final var built = Files.writeString(Files.createDirectory(directory.resolve("work")).resolve("app"), "x");
        final var copy = Files.writeString(directory.resolve("app"), "stripped");
        Files.writeString(BuildRecord.file(built), "{\"executableSha256\": \"2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881\"}");
        BuildRecord.carry(built, copy);
        assertFalse(Files.readString(BuildRecord.file(copy)).contains("2d711642"));
        Files.delete(BuildRecord.file(built));
        BuildRecord.carry(built, copy);
        assertFalse(Files.exists(BuildRecord.file(copy)));
    }

    @Test
    void theVersionOfTheCollectorComesFromItsHeaders() {
        assertEquals("8.2.8", BuildRecord.gcVersion("#define GC_VERSION_MAJOR 8\n#define GC_VERSION_MINOR 2\n#define GC_VERSION_MICRO 8\n"));
        assertEquals("unknown", BuildRecord.gcVersion(""));
    }

    @Test
    void theJdkIsNamedByVersionAndVendor() {
        assertEquals(System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")", BuildRecord.jdk());
    }

    @Test
    void onlyKnownPropertiesAreRecordedAndNoPaths(@TempDir final Path directory) throws Exception {
        final var profile = Files.writeString(directory.resolve("app.profdata"), "x");
        System.setProperty("nabu.pgo", profile.toString());
        System.setProperty("nabu.somethingSecret", "hunter2");
        try {
            final var recorded = BuildRecord.properties();
            assertEquals("app.profdata sha256 2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881", recorded.get("nabu.pgo"));
            assertFalse(recorded.containsKey("nabu.somethingSecret"));
        } finally {
            System.clearProperty("nabu.pgo");
            System.clearProperty("nabu.somethingSecret");
        }
    }

    @Test
    void stringsAreEscaped() {
        final var map = new LinkedHashMap<String, Object>();
        map.put("a", "q\"\\\n");
        map.put("b", true);
        assertEquals("{\"a\": \"q\\\"\\\\\\u000a\", \"b\": true}", BuildRecord.json(map));
    }
}
