package io.github.potjerodekool.nabu.build;

import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * For a module with a {@code module-info.java}: which jars of the class path go on the module path. Those that the descriptor requires,
 * and what those require; the others stay on the class path (as Maven does it).
 */
final class ModulePath {

    record Split(List<Path> modulePath, List<Path> classpath) {
    }

    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern REQUIRES = Pattern.compile("\\brequires\\s+(?:(?:static|transitive)\\s+)*([\\w.]+)\\s*;");

    private ModulePath() {
    }

    /** @param descriptor the module-info.java, or null when there is none */
    static Split split(final Path descriptor, final List<Path> classpath) {
        if (descriptor == null) {
            return new Split(List.of(), classpath);
        }
        final Map<String, Path> jars = new HashMap<>();
        final Map<String, ModuleDescriptor> descriptors = new HashMap<>();
        for (final Path jar : classpath) {
            try {
                for (final ModuleReference reference : ModuleFinder.of(jar).findAll()) {
                    jars.putIfAbsent(reference.descriptor().name(), jar);
                    descriptors.putIfAbsent(reference.descriptor().name(), reference.descriptor());
                }
            } catch (final java.lang.module.FindException e) {
                // a jar that cannot be a module can still be used from the class path
            }
        }
        final var needed = new ArrayDeque<String>();
        try {
            final var text = COMMENTS.matcher(Files.readString(descriptor, StandardCharsets.UTF_8)).replaceAll(" ");
            REQUIRES.matcher(text).results().forEach(r -> needed.add(r.group(1)));
        } catch (final IOException e) {
            throw new BuildException("cannot read " + descriptor + ": " + e.getMessage(), e);
        }
        final var names = new HashSet<String>();
        final var modulePath = new ArrayList<Path>();
        while (!needed.isEmpty()) {
            final String name = needed.pop();
            if (names.add(name) && jars.containsKey(name)) {
                modulePath.add(jars.get(name));
                descriptors.get(name).requires().forEach(r -> needed.add(r.name()));
            }
        }
        return new Split(List.copyOf(modulePath), classpath.stream().filter(p -> !modulePath.contains(p)).toList());
    }
}
