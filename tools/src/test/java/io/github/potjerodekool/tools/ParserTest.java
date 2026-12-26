package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.Module;
import io.github.potjerodekool.tools.model.MutableModule;
import io.github.potjerodekool.tools.model.Repository;
import org.junit.jupiter.api.Test;

import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ParserTest {

    @Test
    void aSecurityTableInProjectTomlIsAllowedAndNotReadHere(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) throws java.io.IOException {
        final var file = dir.resolve("project.toml");
        java.nio.file.Files.writeString(file, "[java]\nmin = 21\n\n[security]\nprofile = \"strict\"\n");
        assertEquals(21, Parser.parseProject(file).jdk().minimalVersion());
        java.nio.file.Files.writeString(file, "[securty]\nprofile = \"strict\"\n");
        assertThrows(ProjectException.class, () -> Parser.parseProject(file));
    }

    @Test
    void parseProject() {
        final var project = Parser.parseProject(Paths.get("src/test/resources/project.toml"));
        final var moduleNames = project.modules().stream()
                .map(Module::name)
                .toList();

        final var jdk = project.jdk();

        assertEquals(List.of("com.example.core", "com.example.payments", "com.example.api"), moduleNames);
        assertEquals("temurin", jdk.preferredDistribution());
        assertEquals(21, jdk.minimalVersion());

        final var repositories = project.repositories().stream()
                .collect(Collectors.toMap(
                        Repository::name,
                        Repository::url
                ));

        assertEquals(
                Map.of("central", "https://repo1.maven.org/maven2"),
                repositories
        );
    }

    @Test
    void classifiersModuleScopesAntlrTestOptionsAndCopies(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) throws java.io.IOException {
        final var file = dir.resolve("module.toml");
        java.nio.file.Files.writeString(file, """
                [module]
                name = "a"
                version = "1"

                [dependencies]
                "org.bytedeco:llvm:${platform}" = { version = "1" }
                "module:compile" = {}
                "module:provided" = { scope = "provided" }
                "module:test" = { scope = "test" }

                [antlr]
                version = "4.13.2"
                visitor = true

                [test]
                jvm-options = ["-Xss1g"]

                [[copy]]
                from = "../runtime"
                into = "nabu/runtime"
                """);

        final var module = Parser.parseModule(file);

        assertEquals("${platform}", module.dependencies().get(0).classifier());
        assertEquals(List.of("compile", "provided"), module.moduleDependencies());
        assertEquals(List.of("provided"), module.providedModuleDependencies());
        assertEquals(List.of("test"), module.testModuleDependencies());
        assertEquals(List.of("src/main/antlr4"), module.antlr().sources());
        assertTrue(module.antlr().visitor());
        assertEquals(List.of("-Xss1g"), module.testJvmOptions());
        assertEquals(List.of("**"), module.copies().get(0).include());
    }

    @Test
    void aModuleDependencyOfScopeRuntimeIsRefused(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path dir) throws java.io.IOException {
        final var file = dir.resolve("module.toml");
        java.nio.file.Files.writeString(file, "[module]\nname = \"a\"\nversion = \"1\"\n[dependencies]\n\"module:b\" = { scope = \"runtime\" }\n");

        assertThrows(ProjectException.class, () -> Parser.parseModule(file));
    }
}
