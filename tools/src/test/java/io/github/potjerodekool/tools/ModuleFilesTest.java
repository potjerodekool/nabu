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
        assertEquals(List.of("src/test/java", "src/test/nabu"), module.testSources());
        assertEquals(List.of("src/test/resources"), module.testResources());
        assertTrue(module.dependencies().isEmpty());
        assertTrue(module.moduleDependencies().isEmpty());
        assertEquals(dir.toAbsolutePath(), module.directory());
    }

    @Test
    void annotationProcessors() throws IOException {
        assertTrue(Parser.parseModule(module(HEAD)).annotationProcessors().isEmpty());
        final var module = Parser.parseModule(module(HEAD + "[annotation-processors]\n\"org.mapstruct:mapstruct-processor\" = { version = \"1.6.3\" }\n\"x:y\" = {}\n"));
        assertEquals(2, module.annotationProcessors().size());
        assertEquals("org.mapstruct", module.annotationProcessors().get(0).groupId());
        assertEquals("1.6.3", module.annotationProcessors().get(0).version());
        assertNull(module.annotationProcessors().get(1).version());
        assertTrue(errorOf(HEAD + "[annotation-processors]\n\"nogroup\" = {}\n").contains("expected \"groupId:artifactId\""));
        assertTrue(errorOf(HEAD + "[annotation-processors]\n\"a:b\" = { scope = \"test\" }\n").contains("scope"));
    }

    @Test
    void nativeSettings() throws IOException {
        assertNull(Parser.parseModule(module(HEAD)).nativeSettings().aot());
        assertTrue(Parser.parseModule(module(HEAD)).nativeSettings().exclude().isEmpty());
        final var settings = Parser.parseModule(module(HEAD + "[native]\naot = \"spring\"\nexclude = [\"a.B\", \"c.\"]\noptions = [\"--opt\", \"NONE\"]\n")).nativeSettings();
        assertEquals("spring", settings.aot());
        assertEquals(List.of("a.B", "c."), settings.exclude());
        assertEquals(List.of("--opt", "NONE"), settings.options());
        assertTrue(settings.removeServices().isEmpty());
        assertEquals(List.of("x.Provider"), Parser.parseModule(module(HEAD + "[native]\nremove-services = [\"x.Provider\"]\n")).nativeSettings().removeServices());
        assertTrue(errorOf(HEAD + "[native]\naot = \"quarkus\"\n").contains("native.aot must be \"spring\""));
        assertTrue(errorOf(HEAD + "[native]\nexcludes = []\n").contains("unknown key native.excludes"));
    }

    @Test
    void testSourcesAndTestResources() throws IOException {
        final var module = Parser.parseModule(module(HEAD + "[sources]\ntest = [\"t\"]\ntest-resources = [\"tr\", \"more\"]\n"));
        assertEquals(List.of("t"), module.testSources());
        assertEquals(List.of("tr", "more"), module.testResources());
        assertTrue(errorOf(HEAD + "[sources]\ntest = \"t\"\n").contains("sources.test must be a list"));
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
        assertTrue(errorOf(HEAD + "[dependencies]\n\"just-a-name\" = { version = \"1\" }\n").contains("groupId:artifactId"));
        assertTrue(errorOf(HEAD + "[sources]\nmain = \"src\"\n").contains("sources.main must be a list"));
        assertTrue(errorOf(HEAD + "[java]\nmax = 25\n").contains("java.min is required"));
        assertTrue(errorOf(HEAD + "[java]\nmin = 25\nmax = 21\n").contains("lower than java.min"));
    }

    @Test
    void aDependencyWithoutAVersionIsLeftToTheDependencyManagement() throws IOException {
        final var module = Parser.parseModule(module(HEAD + "[dependencies]\n\"g:a\" = {}\n\"g:b\" = { scope = \"runtime\" }\n"));
        assertNull(module.dependencies().get(0).version());
        assertEquals("compile", module.dependencies().get(0).scope());
        assertNull(module.dependencies().get(1).version());
        assertEquals("runtime", module.dependencies().get(1).scope());
    }

    @Test
    void dependencyManagementHasImportsAndVersions() throws IOException {
        final var module = Parser.parseModule(module(HEAD + """
                [dependency-management]
                import = ["org.springframework.boot:spring-boot-dependencies:4.1.0", "g:bom:1"]
                "g:a" = { version = "2" }
                "g:b" = { version = "3", scope = "runtime" }
                """));
        final var management = module.dependencyManagement();
        assertEquals(List.of("org.springframework.boot:spring-boot-dependencies:4.1.0", "g:bom:1"), management.imports());
        assertEquals(2, management.dependencies().size());
        assertEquals("g", management.dependencies().get(0).groupId());
        assertEquals("a", management.dependencies().get(0).artifactId());
        assertEquals("2", management.dependencies().get(0).version());
        assertNull(management.dependencies().get(0).scope());
        assertEquals("runtime", management.dependencies().get(1).scope());
        assertFalse(management.isEmpty());
        assertTrue(Parser.parseModule(module(HEAD)).dependencyManagement().isEmpty());
    }

    @Test
    void dependencyManagementMistakesAreErrors() throws IOException {
        assertTrue(errorOf(HEAD + "[dependency-management]\nimport = [\"g:bom\"]\n").contains("groupId:artifactId:version"));
        assertTrue(errorOf(HEAD + "[dependency-management]\nimport = \"g:bom:1\"\n").contains("must be a list"));
        assertTrue(errorOf(HEAD + "[dependency-management]\n\"g:a\" = {}\n").contains("version is required"));
        assertTrue(errorOf(HEAD + "[dependency-management]\n\"g:a\" = { version = \"1\", scop = \"x\" }\n").contains("unknown key"));
        assertTrue(errorOf(HEAD + "[dependency-management]\n\"nocolon\" = { version = \"1\" }\n").contains("groupId:artifactId"));
        assertTrue(errorOf(HEAD + "[dependency-management]\n\"g:a\" = { version = \"1\", scope = \"x\" }\n").contains("scope"));
    }

    @Test
    void theProjectFileCanHaveDependencyManagementToo() throws IOException {
        final Path file = dir.resolve("project.toml");
        Files.writeString(file, "[workspace]\nmembers = []\n\n[dependency-management]\nimport = [\"g:bom:1\"]\n");
        assertEquals(List.of("g:bom:1"), Parser.parseProject(file).dependencyManagement().imports());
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
