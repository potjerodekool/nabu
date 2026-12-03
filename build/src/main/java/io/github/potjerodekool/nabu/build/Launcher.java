package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.model.Module;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Starts the main class of a module in a JVM of the JDK that runs the build, in the directory of the module. The class path goes in an
 * argument file: that of a Spring application is longer than a command line may be.
 */
final class Launcher {

    private Launcher() {
    }

    /** @return the exit code of the program */
    static int run(final Module module, final List<Path> classpath, final List<String> arguments, final PrintStream out) {
        final Path file = module.directory().resolve("target").resolve("nabu").resolve("run.args");
        try {
            final StringBuilder path = new StringBuilder();
            for (final Path p : classpath) {
                if (!path.isEmpty()) {
                    path.append(File.pathSeparatorChar);
                }
                path.append(p.toAbsolutePath());
            }
            Files.writeString(file, "-cp\n\"" + path.toString().replace("\\", "\\\\") + "\"\n", StandardCharsets.UTF_8);

            final List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.add("@" + file);
            command.add(module.mainClass());
            command.addAll(arguments);
            final Process process = new ProcessBuilder(command)
                    .directory(module.directory().toFile())
                    .redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.INHERIT)
                    .start();
            try (InputStream in = process.getInputStream()) {
                final byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    out.flush();
                }
            }
            return process.waitFor();
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot run the program: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException(module.name() + ": the program was interrupted", e);
        }
    }
}
