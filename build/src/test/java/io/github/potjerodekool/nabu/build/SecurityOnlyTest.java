package io.github.potjerodekool.nabu.build;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SecurityOnlyTest {

    @TempDir
    Path dir;

    private int count;

    private Path jar(final String extensions, final boolean tool) throws IOException {
        final Path file = dir.resolve("p" + count++ + ".jar");
        try (var out = new JarOutputStream(Files.newOutputStream(file))) {
            if (extensions != null) {
                out.putNextEntry(new JarEntry("plugin.xml"));
                out.write(("<plugin><id>p</id><extensions>" + extensions + "</extensions></plugin>").getBytes(StandardCharsets.UTF_8));
            }
            if (tool) {
                out.putNextEntry(new JarEntry("security-tool.toml"));
            }
        }
        return file;
    }

    @Test
    void pluginsForNabuSecureAreNotForTheCompiler() throws IOException {
        final var reader = jar("<security-output-format name=\"a\" implementationClass=\"A\"/>", false);
        final var tool = jar("", true);
        final var library = jar(null, false);
        assertTrue(SecurityOnly.all(List.of(reader, tool, library)));
    }

    @Test
    void anythingElseGoesToTheCompiler() throws IOException {
        final var compiler = jar("<code-transformer implementationClass=\"T\"/>", false);
        assertFalse(SecurityOnly.all(List.of(jar("", true), compiler)));
        assertFalse(SecurityOnly.all(List.of(jar("<code-transformer implementationClass=\"T\"/>", true))), "a plugin that is both");
        // nothing that says what it is: the compiler reports it
        assertFalse(SecurityOnly.all(List.of(jar(null, false))));
        assertFalse(SecurityOnly.all(List.of(jar("", false))));
        assertFalse(SecurityOnly.all(List.of()));
    }
}
