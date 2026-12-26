package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.model.Module;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the tests of a module on the JUnit Platform: a JVM of the JDK that runs the build is started with the test class path and the
 * console launcher of JUnit ({@code org.junit.platform.console.ConsoleLauncher}), which finds the test classes in the directory with the
 * compiled tests. The output of the launcher goes to the given stream.
 */
final class TestRunner {

    static final String MAIN_CLASS = "org.junit.platform.console.ConsoleLauncher";

    private TestRunner() {
    }

    private static final java.util.regex.Pattern ARTIFACT = java.util.regex.Pattern.compile("\\$\\{([^:}]+):([^:}]+)}");

    /** The JVM options of the module; {@code ${groupId:artifactId}} stands for the jar of that artifact on the test class path. */
    private static List<String> jvmOptions(final Module module, final List<Path> classpath) {
        return module.testJvmOptions().stream().map(option -> ARTIFACT.matcher(option).replaceAll(match -> {
            final String prefix = match.group(2) + "-";
            final Path jar = classpath.stream()
                    .filter(p -> p.getFileName().toString().startsWith(prefix) && p.getParent() != null && p.getParent().getParent() != null
                            && p.getParent().getParent().getFileName().toString().equals(match.group(2)))
                    .findFirst()
                    .orElseThrow(() -> new BuildException(module.name() + ": test.jvm-options names " + match.group(1) + ":" + match.group(2)
                            + ", which is not on the test class path"));
            return java.util.regex.Matcher.quoteReplacement(jar.toAbsolutePath().toString());
        })).toList();
    }

    /**
     * @param classpath   the test class path, then the jars of the console launcher
     * @param testClasses the directory with the compiled tests
     * @param selection   which tests to run; the XML reports of JUnit go to {@code test-reports} next to the test classes
     * @return the exit code of the launcher: 0 all tests passed, 1 a test failed, 2 no tests were found or the launcher itself failed
     */
    static int run(final Module module, final List<Path> classpath, final Path testClasses, final PrintStream out,
                   final TestSelection selection) {
        final Path directory = testClasses.getParent();
        final Path arguments = directory.resolve("test.args");
        try {
            // an argument file: the class path of a big module is longer than a command line may be
            // the directory with the tests must be on the class path: the launcher ignores a root that is not
            final StringBuilder path = new StringBuilder(testClasses.toAbsolutePath().toString());
            for (final Path p : classpath) {
                if (!path.isEmpty()) {
                    path.append(java.io.File.pathSeparatorChar);
                }
                path.append(p.toAbsolutePath());
            }
            Files.writeString(arguments, "-cp\n\"" + path.toString().replace("\\", "\\\\") + "\"\n", StandardCharsets.UTF_8);

            final List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.addAll(jvmOptions(module, classpath));
            command.add("@" + arguments);
            command.add(MAIN_CLASS);
            command.add("execute");
            command.addAll(selection.arguments(testClasses));
            command.add("--reports-dir=" + directory.resolve("test-reports"));
            command.add("--disable-banner");
            command.add("--disable-ansi-colors");
            command.add("--details=summary");
            command.add("--fail-if-no-tests");

            final Process process = new ProcessBuilder(command)
                    .directory(module.directory().toFile())
                    .redirectErrorStream(true)
                    .start();
            try (InputStream in = process.getInputStream()) {
                final byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            }
            out.flush();
            return process.waitFor();
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot run the tests: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException(module.name() + ": the tests were interrupted", e);
        }
    }
}
