package io.github.potjerodekool.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModuleFilesTest {

    private static final String HEAD = """
            [module]
            name = "a"
            version = "1"
            """;

    @TempDir
    Path dir;

    private Path module(final String text) throws IOException {
        final Path file = dir.resolve("module.toml");
        Files.writeString(file, text);
        return file;
    }

    private String errorOf(final String text) throws IOException {
        final Path file = module(text);
        return assertThrows(ProjectException.class, () -> Parser.parseModule(file)).getMessage();
    }

    @Test
    void defaults() throws IOException {
        final var module = Parser.parseModule(module(HEAD));
        assertEquals("a", module.name());
        assertNull(module.mainClass());
        assertNull(module.jdk());
        assertEquals(List.of("src/main/java", "src/main/nabu"), module.sources());
        assertEquals(List.of("src/main/resources"), module.resources());
        assertTrue(module.dependencies().isEmpty());
        assertTrue(module.moduleDependencies().isEmpty());
        assertEquals(dir.toAbsolutePath(), module.directory());
    }

    @Test
    void sourcesMainAndDependencies() throws IOException {
        final var module = Parser.parseModule(module("""
                [module]
                name = "a"
                version = "1"
                main = "a.Main"

                [sources]
                main = ["src"]
                resources = ["res", "more"]

                [dependencies]
                "com.google.guava:guava" = { version = "32.1.3" }
                "org.junit.jupiter:junit-jupiter-api" = { version = "5.10.0", scope = "test" }
                "module:b" = {}
                """));
        assertEquals("a.Main", module.mainClass());
        assertEquals(List.of("src"), module.sources());
        assertEquals(List.of("res", "more"), module.resources());
        assertEquals(List.of("compile", "test"), module.dependencies().stream().map(d -> d.scope()).toList());
        assertEquals(List.of("b"), module.moduleDependencies());
        assertEquals(2, module.dependencies().size());
    }

    @Test
    void unknownKeysAreErrors() throws IOException {
        assertTrue(errorOf(HEAD + "mian = \"a.Main\"\n").contains("unknown key module.mian"));
        assertTrue(errorOf(HEAD + "[dependencies]\n\"g:a\" = { version = \"1\", scop = \"test\" }\n")
                .contains("unknown key dependencies.\"g:a\".scop"));
        assertTrue(errorOf(HEAD + "[depend]\n").contains("unknown key depend"));
    }

    @Test
    void errorsNameTheFileAndTheKey() throws IOException {
        final String message = errorOf("[module]\nname = \"a\"\n");
        assertTrue(message.startsWith(dir.resolve("module.toml").toString()), message);
        assertTrue(message.contains("module.version is required"), message);
    }

    @Test
    void wrongTypesAndValues() throws IOException {
        assertTrue(errorOf("[module]\nname = 5\nversion = \"1\"\n").contains("module.name must be a non-empty string"));
        assertTrue(errorOf(HEAD + "[dependencies]\n\"g:a\" = { version = \"1\", scope = \"everywhere\" }\n").contains("scope"));
        assertTrue(errorOf(HEAD + "[dependencies]\n\"g:a\" = {}\n").contains("version is required"));
        assertTrue(errorOf(HEAD + "[dependencies]\n\"just-a-name\" = { version = \"1\" }\n").contains("groupId:artifactId"));
        assertTrue(errorOf(HEAD + "[sources]\nmain = \"src\"\n").contains("sources.main must be a list"));
        assertTrue(errorOf(HEAD + "[java]\nmax = 25\n").contains("java.min is required"));
        assertTrue(errorOf(HEAD + "[java]\nmin = 25\nmax = 21\n").contains("lower than java.min"));
    }

    @Test
    void moduleDependencyTakesNoVersion() throws IOException {
        assertTrue(errorOf(HEAD + "[dependencies]\n\"module:b\" = { version = \"1\" }\n").contains("unknown key"));
    }

    @Test
    void notToml() throws IOException {
        assertTrue(errorOf("[module\nname = ").contains("not valid TOML"));
    }

    @Test
    void theModuleTableIsRequired() throws IOException {
        assertTrue(errorOf("[java]\nmin = 21\n").contains("[module] is required"));
    }
}
