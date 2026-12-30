package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.FindingCategory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a tool that analyses class files needs, without the tool. */
class ClassToolSupportTest {

    @TempDir
    Path dir;

    @Test
    void aJarRunsWithTheJavaOfTheMachineAndItsFirstDefinitionsAreForTheVirtualMachine() {
        final var runtime = new LocalProcessRuntime(Map.of("JAVA_HOME", "/jdk"));
        final var request = new ToolRuntime.RunRequest(Path.of("/tool/lib/x.jar"), List.of("-Da=b|c", "-textui", "-Dnot=vm"), List.of(), 1, 1,
                Path.of("/tool"), null, false);
        assertEquals(List.of(Path.of("/jdk", "bin", "java").toString(), "-Da=b|c", "-jar", request.executable().toString(), "-textui", "-Dnot=vm"),
                runtime.commandLine(request));
    }

    @Test
    void aModuleWithSourcesAndNoClassesIsMissingAndOneWithoutSourcesIsNot() throws IOException {
        Files.writeString(dir.resolve("project.toml"), "[workspace]\nmembers = [\"app\", \"docs\"]\n");
        for (final var module : List.of("app", "docs")) {
            Files.createDirectories(dir.resolve(module));
            Files.writeString(dir.resolve(module).resolve("module.toml"), "[module]\nname = \"" + module + "\"\nversion = \"1\"\n");
        }
        Files.writeString(Files.createDirectories(dir.resolve("app/src/main/java")).resolve("A.java"), "class A {}");
        assertEquals(List.of("app"), ProjectClasses.find(dir, "x").missing());
        Files.write(Files.createDirectories(dir.resolve("app/target/nabu/classes")).resolve("A.class"), new byte[]{1});
        final var found = ProjectClasses.find(dir, "x");
        assertTrue(found.missing().isEmpty());
        assertEquals(1, found.directories().size());
        assertEquals(1, found.sources().size());
    }

    @Test
    void aSarifPathBelowANamedBaseIsAPathOfTheProject() {
        // a space, escaped in the URI
        final var base = dir.resolve("my src").toUri().toString();
        final var sarif = """
                {"runs":[{"originalUriBaseIds":{"7":{"uri":"%s"}},"results":[{"ruleId":"R","message":{"text":"m"},
                "locations":[{"physicalLocation":{"artifactLocation":{"uri":"p/A.java","uriBaseId":"7"},"region":{"startLine":3}}}]}]}]}
                """.formatted(base);
        final var finding = SarifAdapter.parse(sarif, "t", FindingCategory.CODE, dir).getFirst();
        assertEquals("my src/p/A.java", finding.location().path());
    }
}
