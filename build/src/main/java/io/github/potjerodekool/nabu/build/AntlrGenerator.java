package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.model.Antlr;
import io.github.potjerodekool.tools.model.Module;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Generates the sources of the ANTLR grammars of a module into {@code target/nabu/generated-sources/antlr4}, with the generator in a JVM
 * of its own. The package of a generated file is what the {@code @header} of the grammar says.
 */
final class AntlrGenerator {

    private AntlrGenerator() {
    }

    /** @return the directory with the generated sources */
    static Path generate(final Module module, final List<Path> tool) {
        final Antlr antlr = module.antlr();
        final Path target = module.directory().resolve("target").resolve("nabu").toAbsolutePath().normalize();
        final Path output = target.resolve("generated-sources").resolve("antlr4");
        delete(module, output);
        int number = 0;
        for (final String source : antlr.sources()) {
            final Path directory = module.directory().resolve(source).toAbsolutePath().normalize();
            final List<String> grammars;
            try (Stream<Path> files = Files.isDirectory(directory) ? Files.list(directory) : Stream.empty()) {
                grammars = files.map(f -> f.getFileName().toString()).filter(f -> f.endsWith(".g4")).sorted().toList();
            } catch (final IOException e) {
                throw new BuildException(module.name() + ": cannot read " + directory + ": " + e.getMessage(), e);
            }
            if (grammars.isEmpty()) {
                throw new BuildException(module.name() + ": no .g4 files in " + source + " (antlr.sources)");
            }
            final Path out = output.resolve(String.valueOf(++number));
            final List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            command.add("-cp");
            command.add(String.join(File.pathSeparator, tool.stream().map(p -> p.toAbsolutePath().toString()).toList()));
            command.add("org.antlr.v4.Tool");
            command.add("-encoding");
            command.add("UTF-8");
            command.add("-o");
            command.add(out.toString());
            command.add("-lib");
            command.add(directory.toString());
            command.add("-Xexact-output-dir");
            if (antlr.visitor()) {
                command.add("-visitor");
            }
            command.addAll(grammars);
            run(module, directory, command);
        }
        return output;
    }

    private static void run(final Module module, final Path directory, final List<String> command) {
        try {
            final Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
            final String output;
            try (var in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (process.waitFor() != 0) {
                throw new BuildException(module.name() + ": ANTLR failed:\n" + output.strip());
            }
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot run ANTLR: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException(module.name() + ": ANTLR was interrupted", e);
        }
    }

    private static void delete(final Module module, final Path directory) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot clean " + directory + ": " + e.getMessage(), e);
        }
    }
}
