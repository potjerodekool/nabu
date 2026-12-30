package io.github.potjerodekool.nabu.cli;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AnalyzeTest {

    @Test
    void theBuildTakesTheFileAndTheGateTheDirectory() {
        final var analyze = Nabu.Analyze.of(List.of("--project", "p", "--module", "a", "--offline", "--data", "d"));
        assertEquals(List.of("build", "a", "--offline", "--project", Path.of("p", "project.toml").toString()), analyze.build());
        assertEquals(List.of("gate", "build", "--module", "a", "--data", "d", "--project", Path.of("p").toAbsolutePath().toString()), analyze.gate());
    }

    @Test
    void otherOptionsAreRefused() {
        assertNull(Nabu.Analyze.of(List.of("--full")));
        assertNull(Nabu.Analyze.of(List.of("--project")));
    }
}
