package io.github.potjerodekool.nabu.build;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/**
 * Packs a directory of classes and resources into a jar. The jar is the same bytes every time for the same files: the manifest
 * comes first and holds nothing that changes, the entries are in alphabetical order and all have the same time.
 */
final class JarWriter {

    private static final LocalDateTime TIME = LocalDateTime.of(2000, 1, 1, 0, 0);

    private JarWriter() {
    }

    static void write(final Path directory, final Path jar, final String mainClass, final String title, final String version) {
        final Manifest manifest = new Manifest();
        final Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.putValue("Created-By", "nabu build");
        main.putValue("Implementation-Title", title);
        main.putValue("Implementation-Version", version);
        if (mainClass != null) {
            main.put(Attributes.Name.MAIN_CLASS, mainClass);
        }

        final List<Path> files = new ArrayList<>();
        final List<Path> directories = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.filter(p -> !p.equals(directory)).forEach(p -> (Files.isDirectory(p) ? directories : files).add(p));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        final List<String> entries = new ArrayList<>();
        directories.forEach(p -> entries.add(name(directory, p) + "/"));
        files.forEach(p -> entries.add(name(directory, p)));
        entries.removeIf(e -> e.equals("META-INF/MANIFEST.MF") || e.equals("META-INF/"));
        entries.sort(String::compareTo);

        final Path temp = jar.resolveSibling(jar.getFileName() + ".part");
        try {
            Files.createDirectories(jar.toAbsolutePath().getParent());
            try (OutputStream out = Files.newOutputStream(temp); JarOutputStream jos = new JarOutputStream(out)) {
                // META-INF/ and the manifest come first (the manifest is written here, not by JarOutputStream: that gives it the
                // time of now)
                final ZipEntry meta = new ZipEntry("META-INF/");
                meta.setTimeLocal(TIME);
                jos.putNextEntry(meta);
                jos.closeEntry();
                final ZipEntry manifestEntry = new ZipEntry("META-INF/MANIFEST.MF");
                manifestEntry.setTimeLocal(TIME);
                jos.putNextEntry(manifestEntry);
                manifest.write(jos);
                jos.closeEntry();
                for (final String entry : entries) {
                    final ZipEntry zip = new ZipEntry(entry);
                    zip.setTimeLocal(TIME);
                    jos.putNextEntry(zip);
                    if (!entry.endsWith("/")) {
                        Files.copy(directory.resolve(entry), jos);
                    }
                    jos.closeEntry();
                }
            }
            Files.move(temp, jar, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new BuildException("cannot write " + jar + ": " + e.getMessage(), e);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (final IOException e) {
                // a leftover temporary file
            }
        }
    }

    private static String name(final Path root, final Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }
}
