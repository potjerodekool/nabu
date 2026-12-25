package io.github.potjerodekool.nabu.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * The JDK of a {@code nabu} that was made a native executable. A JVM knows its own JDK ({@code java.home}); an executable has none, while the compilers read the classes of the JDK
 * and the build starts {@code java} for tests and {@code run}. So the property is set from {@code NABU_JAVA_HOME}, {@code JAVA_HOME} or the {@code javac} on the {@code PATH}.
 */
final class JavaHome {

    private JavaHome() {
    }

    /** Sets {@code java.home} when it is not set and a JDK is found; a JVM keeps its own. */
    static void ensure(final Properties properties, final Map<String, String> environment) {
        if (properties.getProperty("java.home") != null) {
            return;
        }
        final var found = find(environment);
        if (found != null) {
            properties.setProperty("java.home", found.toString());
        }
    }

    static Path find(final Map<String, String> environment) {
        for (final var variable : new String[]{"NABU_JAVA_HOME", "JAVA_HOME"}) {
            final var value = environment.get(variable);
            if (value != null && !value.isBlank()) {
                // a variable that names no JDK is not skipped for another JDK: that would build with a Java that was not asked for
                return jdk(value);
            }
        }
        final var path = environment.getOrDefault("PATH", environment.getOrDefault("Path", ""));
        for (final var directory : path.split(Pattern.quote(java.io.File.pathSeparator))) {
            for (final var name : new String[]{"javac", "javac.exe"}) {
                try {
                    final var javac = Path.of(directory, name);
                    if (!directory.isBlank() && Files.isRegularFile(javac)) {
                        final var real = javac.toRealPath();
                        final var home = real.getParent() == null ? null : real.getParent().getParent();
                        if (home != null && jdk(home.toString()) != null) {
                            return home;
                        }
                    }
                } catch (final IOException | InvalidPathException e) {
                    // the next one
                }
            }
        }
        return null;
    }

    /** The directory if it is a JDK (it has {@code lib/modules}), else null. */
    private static Path jdk(final String directory) {
        try {
            final var home = Path.of(directory).toAbsolutePath();
            return Files.isRegularFile(home.resolve("lib").resolve("modules")) ? home : null;
        } catch (final InvalidPathException e) {
            return null;
        }
    }
}
