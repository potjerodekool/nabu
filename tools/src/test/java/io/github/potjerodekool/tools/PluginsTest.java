package io.github.potjerodekool.tools;

import io.github.potjerodekool.tools.model.PluginDeclaration;
import io.github.potjerodekool.tools.model.Project;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code [plugins]} and {@code [plugin-management]}: read by the parser, combined per module by {@link Plugins#of}. */
class PluginsTest {

    @TempDir
    Path dir;

    @Test
    void theProjectGivesEveryModuleItsPluginsAndAModuleAddsOrSwitchesOff() throws IOException {
        final var project = project("""
                [plugins]
                "com.acme:a" = { version = "1.0" }
                "com.acme:b" = { version = "2.0" }

                [plugin-management]
                "com.acme:c" = { version = "3.0" }
                """, "one", """
                [plugins]
                "com.acme:b" = { enabled = false }
                "com.acme:c" = {}
                "com.acme:a" = { version = "1.1" }
                """, "two", "");

        assertEquals(List.of(new PluginDeclaration("com.acme", "a", "1.1", true), new PluginDeclaration("com.acme", "c", "3.0", true)),
                Plugins.of(project, module(project, "one")));
        assertEquals(List.of(new PluginDeclaration("com.acme", "a", "1.0", true), new PluginDeclaration("com.acme", "b", "2.0", true)),
                Plugins.of(project, module(project, "two")));
        assertEquals(List.of(), Checks.check(project, Runtime.version().feature()));
    }

    @Test
    void aModuleWithoutVersionKeepsTheVersionOfTheProject() throws IOException {
        final var project = project("[plugins]\n\"com.acme:a\" = { version = \"1.0\" }\n", "one", "[plugins]\n\"com.acme:a\" = {}\n");

        assertEquals("1.0", Plugins.of(project, module(project, "one")).getFirst().version());
    }

    @Test
    void aPluginWithoutAnyVersionIsAProblemOfNabuCheck() throws IOException {
        final var project = project("", "one", "[plugins]\n\"com.acme:a\" = {}\n");

        final var e = assertThrows(ProjectException.class, () -> Plugins.of(project, module(project, "one")));
        assertTrue(e.getMessage().contains("has no version") && e.getMessage().contains("[plugin-management]"), e.getMessage());
        assertEquals(1, Checks.check(project, Runtime.version().feature()).size());
    }

    @Test
    void switchingOffAPluginTheProjectDoesNotHaveIsAnError() throws IOException {
        final var project = project("", "one", "[plugins]\n\"com.acme:typo\" = { enabled = false }\n");

        final var e = assertThrows(ProjectException.class, () -> Plugins.of(project, module(project, "one")));
        assertTrue(e.getMessage().contains("com.acme:typo"), e.getMessage());
    }

    @Test
    void theParserRefusesWhatIsNotAPlugin() throws IOException {
        assertRefused("[plugins]\n\"a/path\" = { version = \"1\" }\n", "expected \"groupId:artifactId\" or a marketplace id");
        assertRefused("[plugins]\n\"com.acme:\" = { version = \"1\" }\n", "or a marketplace id");
        assertRefused("[plugins]\n\"com.acme:a\" = { version = \"1\", enabled = \"no\" }\n", "expected true or false");
        assertRefused("[plugins]\n\"com.acme:a\" = { version = \"1\", scope = \"test\" }\n", "scope");
        assertRefused("[plugin-management]\n\"com.acme:a\" = {}\n", "a version is required");
        assertRefused("[plugin-management]\n\"com.acme:a\" = { version = \"1\", enabled = false }\n", "enabled");
    }

    @Test
    void aKeyWithoutColonIsAMarketplaceId() throws IOException {
        final var project = project("[plugins]\n\"com.acme.jpa\" = { version = \"1\" }\n", "one", "");

        final var plugin = Plugins.of(project, module(project, "one")).getFirst();

        assertTrue(plugin.marketplace());
        assertEquals("com.acme.jpa", plugin.key());
    }

    private void assertRefused(final String toml, final String expected) throws IOException {
        final Path file = Files.writeString(dir.resolve("refused.toml"), toml);
        final var e = assertThrows(ProjectException.class, () -> Parser.parseProject(file));
        assertTrue(e.getMessage().contains(expected), e.getMessage());
    }

    private Project project(final String projectToml, final String... modules) throws IOException {
        final StringBuilder members = new StringBuilder();
        for (int i = 0; i < modules.length; i += 2) {
            members.append(members.isEmpty() ? "" : ", ").append('"').append(modules[i]).append('"');
            Files.createDirectories(dir.resolve(modules[i]));
            Files.writeString(dir.resolve(modules[i]).resolve("module.toml"),
                    "[module]\nname = \"" + modules[i] + "\"\nversion = \"1\"\n\n" + modules[i + 1]);
        }
        final Path file = Files.writeString(dir.resolve("project.toml"), "[workspace]\nmembers = [" + members + "]\n\n" + projectToml);
        return Parser.parseProject(file);
    }

    private static io.github.potjerodekool.tools.model.Module module(final Project project, final String name) {
        return project.modules().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }
}
