package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DifferencesTest {

    @TempDir
    Path dir;

    @Test
    void aPlaceIsItsCodeAndSubjectWithoutTheCallers() throws Exception {
        final var report = Files.writeString(dir.resolve("p.differences.txt"), """
                # NABU-N001 (1) native method without an implementation: calling it stops the program
                # instead: avoid the API
                app.Native_read$I32
                    from a root of the build
                      -> app.Main.main

                # NABU-N006 (1) static field
                # instead: use the class
                app.Other_field
                """);
        assertEquals(List.of("NABU-N001 app.Native_read$I32", "NABU-N006 app.Other_field"), List.copyOf(Differences.read(report)));
    }

    @Test
    void noReportIsNoPlaces() throws Exception {
        assertTrue(Differences.read(dir.resolve("none")).isEmpty());
    }
}
