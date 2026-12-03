package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.tools.model.Module;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Takes the {@code META-INF/services/<interface>} entries of the named service interfaces out of the jars of a class path, in copies: the
 * jars of the repository stay what they are. Used by {@code nabu native} for services that cannot work in a native image.
 */
final class ServiceRemover {

    private ServiceRemover() {
    }

    /** @return the class path with the jars that had such an entry replaced by their copy in {@code directory}; the other entries as they were */
    static List<Path> apply(final Module module, final List<Path> classpath, final List<String> services, final Path directory) {
        if (services.isEmpty()) {
            return classpath;
        }
        final Set<String> names = Set.copyOf(services.stream().map(s -> "META-INF/services/" + s).toList());
        final List<Path> result = new ArrayList<>();
        for (final Path entry : classpath) {
            if (!Files.isRegularFile(entry) || !entry.toString().endsWith(".jar")) {
                result.add(entry);
                continue;
            }
            try (ZipFile zip = new ZipFile(entry.toFile())) {
                final boolean has = zip.stream().anyMatch(e -> names.contains(e.getName()));
                if (!has) {
                    result.add(entry);
                    continue;
                }
                Files.createDirectories(directory);
                final Path copy = directory.resolve(entry.getFileName());
                try (OutputStream file = Files.newOutputStream(copy); ZipOutputStream out = new ZipOutputStream(file)) {
                    final Enumeration<? extends ZipEntry> entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        final ZipEntry e = entries.nextElement();
                        if (names.contains(e.getName())) {
                            continue;
                        }
                        final ZipEntry copied = new ZipEntry(e.getName());
                        copied.setTime(e.getTime());
                        out.putNextEntry(copied);
                        if (!e.isDirectory()) {
                            try (InputStream in = zip.getInputStream(e)) {
                                in.transferTo(out);
                            }
                        }
                        out.closeEntry();
                    }
                }
                result.add(copy);
            } catch (final IOException e) {
                throw new BuildException(module.name() + ": cannot remove a service from " + entry + ": " + e.getMessage(), e);
            }
        }
        return result;
    }
}
