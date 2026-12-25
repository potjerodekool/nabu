package io.github.potjerodekool.nabu.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Where a native {@code nabu} finds its JDK. */
class JavaHomeTest {

    @TempDir
    Path dir;

    private Path jdk(final String name) throws IOException {
        final var home = dir.resolve(name);
        Files.createDirectories(home.resolve("lib"));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("lib/modules"), "");
        Files.writeString(home.resolve("bin/javac"), "");
        return home;
    }

    @Test
    void theVariablesComeBeforeThePathAndAJvmKeepsItsOwn() throws Exception {
        final var first = jdk("first");
        final var second = jdk("second");
        final var path = second.resolve("bin").toString();
        assertEquals(first, JavaHome.find(Map.of("JAVA_HOME", first.toString(), "PATH", path)));
        assertEquals(second, JavaHome.find(Map.of("NABU_JAVA_HOME", second.toString(), "JAVA_HOME", first.toString())));
        assertEquals(second.toRealPath(), JavaHome.find(Map.of("PATH", path)));

        final var properties = new Properties();
        JavaHome.ensure(properties, Map.of("JAVA_HOME", first.toString()));
        assertEquals(first.toString(), properties.getProperty("java.home"));
        JavaHome.ensure(properties, Map.of("JAVA_HOME", second.toString()));
        assertEquals(first.toString(), properties.getProperty("java.home"));
    }

    @Test
    void aVariableThatNamesNoJdkIsNotReplacedByAnother() throws Exception {
        final var other = jdk("other");
        assertNull(JavaHome.find(Map.of("JAVA_HOME", dir.resolve("none").toString(), "PATH", other.resolve("bin").toString())));
        assertNull(JavaHome.find(Map.of()));
    }
}
