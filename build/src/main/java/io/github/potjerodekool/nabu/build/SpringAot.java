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
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Spring Boot's ahead-of-time step, as {@code mvn spring-boot:process-aot} runs it: {@code SpringApplicationAotProcessor} is started with the
 * class path of the application and writes Java sources, resources (reflection and proxy hints) and classes (the CGLIB proxies) for the
 * beans it found. The sources are compiled with {@code javac}. A native image needs all three: without them Spring stops at start with
 * {@code AotInitializerNotFoundException}.
 */
final class SpringAot {

    static final String PROCESSOR = "org.springframework.boot.SpringApplicationAotProcessor";

    private SpringAot() {
    }

    /**
     * @param classpath the class path of the application (its jar first)
     * @return the entries that go in front of the class path of the native build: the classes, then the resources of the AOT step
     */
    static List<Path> run(final Module module, final List<Path> classpath, final int release, final PrintStream out) {
        final Path root = module.directory().resolve("target").resolve("nabu").resolve("aot");
        final Path sources = root.resolve("sources");
        final Path resources = root.resolve("resources");
        final Path classes = root.resolve("classes");
        try {
            deleteTree(root);
            Files.createDirectories(sources);
            Files.createDirectories(resources);
            Files.createDirectories(classes);
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot prepare " + root + ": " + e.getMessage(), e);
        }
        if (module.mainClass() == null) {
            throw new BuildException(module.name() + ": the Spring AOT step needs the main class of the application (main in [module])");
        }

        final Path arguments = root.resolve("aot.args");
        try {
            final List<Path> runPath = new ArrayList<>(classpath);
            final Path patch = root.resolve("patch");
            switch (CglibMethodOrder.patch(classpath, patch)) {
                case PATCHED -> runPath.add(0, patch);
                case NOT_RECOGNIZED -> out.println("    warning: " + module.name() + ": this version of Spring's FastClassEmitter is not recognized, so the methods of its CGLIB proxies "
                        + "are not numbered in a fixed order: two builds may give different executables (check with nabu reproduce --native)");
                case ABSENT -> {
                }
            }
            final StringBuilder path = new StringBuilder();
            for (final Path p : runPath) {
                if (!path.isEmpty()) {
                    path.append(File.pathSeparatorChar);
                }
                path.append(p.toAbsolutePath());
            }
            Files.writeString(arguments, "-cp\n\"" + path.toString().replace("\\", "\\\\") + "\"\n", StandardCharsets.UTF_8);
            final List<String> command = new ArrayList<>();
            command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            // What Spring generates follows the order of sets of objects, which follows their hash codes. These are random by default, so two builds of the
            // same source gave other code. With mode 2 every identity hash code is
            // the same. Mode 3, a counter, was not enough: its numbers follow the order in which threads ask. A JVM that does not know the option ignores it.
            command.addAll(List.of("-XX:+IgnoreUnrecognizedVMOptions", "-XX:+UnlockExperimentalVMOptions", "-XX:hashCode=2"));
            command.add("@" + arguments);
            command.add(PROCESSOR);
            command.add(module.mainClass());
            command.add(sources.toString());
            command.add(resources.toString());
            command.add(classes.toString());
            command.add("nabu");
            command.add(module.name());
            final Process process = new ProcessBuilder(command).directory(module.directory().toFile()).redirectErrorStream(true).start();
            try (InputStream in = process.getInputStream()) {
                in.transferTo(out);
            }
            final int code = process.waitFor();
            if (code != 0) {
                throw new BuildException(module.name() + ": the Spring AOT step ended with exit code " + code);
            }
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot run the Spring AOT step: " + e.getMessage(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BuildException(module.name() + ": the Spring AOT step was interrupted", e);
        }

        final List<Path> generated;
        try (Stream<Path> walk = Files.walk(sources)) {
            generated = walk.filter(f -> f.toString().endsWith(".java")).sorted().toList();
        } catch (final IOException e) {
            throw new BuildException(module.name() + ": cannot read " + sources + ": " + e.getMessage(), e);
        }
        final List<String> messages = new ArrayList<>();
        if (!generated.isEmpty()) {
            final List<Path> compilePath = new ArrayList<>(classpath);
            compilePath.add(classes);
            ModuleBuilder.compileGenerated(module, generated, compilePath, classes, release, messages);
        }
        messages.forEach(m -> out.println("    " + m));
        out.println("aot " + module.name() + "  " + generated.size() + " generated sources compiled");
        return List.of(classes, resources);
    }

    private static void deleteTree(final Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
