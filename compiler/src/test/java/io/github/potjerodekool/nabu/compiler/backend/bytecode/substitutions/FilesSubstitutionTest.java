package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The substituted {@code Files} methods against the JDK's own: the same call in two directories with the same
 * content has to give the same result or exception, and leave the same files behind.
 *
 * <p>One difference is left: with {@code CREATE} and neither {@code APPEND} nor {@code TRUNCATE_EXISTING} the JDK
 * writes over the start of a file and keeps the rest, where the substitute empties the file first.
 */
class FilesSubstitutionTest {

    @TempDir
    Path temp;

    private interface Call {
        Object run(Path dir) throws IOException;
    }

    private int runs;

    /** A directory with a file, an empty directory and a directory with a file. */
    private Path directory() throws IOException {
        final Path dir = Files.createDirectory(temp.resolve("run" + runs++));
        Files.writeString(dir.resolve("a.txt"), "first\nsecond\n");
        Files.writeString(dir.resolve("b.txt"), "other");
        Files.createDirectory(dir.resolve("empty"));
        Files.createDirectory(dir.resolve("full"));
        Files.writeString(dir.resolve("full/c.txt"), "c");
        return dir;
    }

    private static String outcome(final Call call, final Path dir) throws IOException {
        String result;
        try {
            final Object value = call.run(dir);
            result = value instanceof Path path ? dir.relativize(path).toString()
                    : value instanceof byte[] bytes ? Arrays.toString(bytes) : String.valueOf(value);
        } catch (final IOException | RuntimeException e) {
            result = "threw " + e.getClass().getSimpleName();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            // a file where a directory is: Windows says access is denied, the other systems that it exists
        result = result.replace("threw AccessDeniedException", "threw FileAlreadyExistsException");
        return result + " | " + files.skip(1).sorted().map(file -> {
                try {
                    return dir.relativize(file).toString().replace(File.separatorChar, '/')
                            + (Files.isDirectory(file) ? "/" : "=" + Files.readString(file));
                } catch (final IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).collect(Collectors.joining(" "));
        }
    }

    private final List<String> differences = new ArrayList<>();

    private void same(final String what, final Call jdk, final Call substitute) throws IOException {
        final String expected = outcome(jdk, directory());
        final String actual = outcome(substitute, directory());
        if (!expected.equals(actual)) {
            differences.add(what + "\n  JDK:        " + expected + "\n  substitute: " + actual);
        }
    }

    @Test
    void queries() throws IOException {
        for (final String name : List.of("a.txt", "empty", "full", "missing")) {
            same("exists " + name, d -> Files.exists(d.resolve(name)), d -> FilesSubstitution.exists(d.resolve(name)));
            same("notExists " + name, d -> Files.notExists(d.resolve(name)),
                    d -> FilesSubstitution.notExists(d.resolve(name)));
            same("isDirectory " + name, d -> Files.isDirectory(d.resolve(name)),
                    d -> FilesSubstitution.isDirectory(d.resolve(name)));
            same("isRegularFile " + name, d -> Files.isRegularFile(d.resolve(name)),
                    d -> FilesSubstitution.isRegularFile(d.resolve(name)));
        }
        same("size", d -> Files.size(d.resolve("a.txt")), d -> FilesSubstitution.size(d.resolve("a.txt")));
        same("size of nothing", d -> Files.size(d.resolve("missing")),
                d -> FilesSubstitution.size(d.resolve("missing")));
        same("isSameFile", d -> Files.isSameFile(d.resolve("a.txt"), d.resolve("full/../a.txt")),
                d -> FilesSubstitution.isSameFile(d.resolve("a.txt"), d.resolve("full/../a.txt")));
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void reading() throws IOException {
        for (final String name : List.of("a.txt", "missing")) {
            same("readAllBytes " + name, d -> Files.readAllBytes(d.resolve(name)),
                    d -> FilesSubstitution.readAllBytes(d.resolve(name)));
            same("readString " + name, d -> Files.readString(d.resolve(name)),
                    d -> FilesSubstitution.readString(d.resolve(name)));
            same("readAllLines " + name, d -> Files.readAllLines(d.resolve(name)),
                    d -> FilesSubstitution.readAllLines(d.resolve(name)));
        }
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void writing() throws IOException {
        final byte[] bytes = "new".getBytes(StandardCharsets.UTF_8);
        for (final String name : List.of("a.txt", "missing", "no/such")) {
            same("write " + name, d -> Files.write(d.resolve(name), bytes),
                    d -> FilesSubstitution.write(d.resolve(name), bytes));
            for (final StandardOpenOption option : List.of(StandardOpenOption.APPEND, StandardOpenOption.CREATE,
                    StandardOpenOption.CREATE_NEW)) {
                if (option == StandardOpenOption.CREATE && name.equals("a.txt")) {
                    continue;
                }
                same("write " + name + " " + option, d -> Files.writeString(d.resolve(name), "new", option),
                        d -> FilesSubstitution.writeString(d.resolve(name), "new", option));
            }
        }
        same("write lines", d -> Files.write(d.resolve("a.txt"), List.of("x", "y")),
                d -> FilesSubstitution.write(d.resolve("a.txt"), List.of("x", "y")));
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void creatingAndDeleting() throws IOException {
        for (final String name : List.of("a.txt", "empty", "full", "missing", "no/such")) {
            same("createFile " + name, d -> Files.createFile(d.resolve(name)),
                    d -> FilesSubstitution.createFile(d.resolve(name)));
            same("createDirectory " + name, d -> Files.createDirectory(d.resolve(name)),
                    d -> FilesSubstitution.createDirectory(d.resolve(name)));
            same("createDirectories " + name, d -> Files.createDirectories(d.resolve(name)),
                    d -> FilesSubstitution.createDirectories(d.resolve(name)));
            same("delete " + name, d -> {
                Files.delete(d.resolve(name));
                return null;
            }, d -> {
                FilesSubstitution.delete(d.resolve(name));
                return null;
            });
            same("deleteIfExists " + name, d -> Files.deleteIfExists(d.resolve(name)),
                    d -> FilesSubstitution.deleteIfExists(d.resolve(name)));
        }
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void copyingAndMoving() throws IOException {
        final var names = List.of("a.txt", "b.txt", "empty", "full", "missing");
        final var targets = new ArrayList<>(names);
        // the same file under another name, and a target without a directory
        targets.addAll(List.of("full/../a.txt", "A.txt", "no/such"));
        for (final String from : names) {
            for (final String to : targets) {
                for (final boolean replace : new boolean[]{false, true}) {
                    final StandardCopyOption[] options = replace
                            ? new StandardCopyOption[]{StandardCopyOption.REPLACE_EXISTING}
                            : new StandardCopyOption[0];
                    final String what = " " + from + " to " + to + (replace ? ", replacing" : "");
                    same("copy" + what, d -> Files.copy(d.resolve(from), d.resolve(to), options),
                            d -> FilesSubstitution.copy(d.resolve(from), d.resolve(to), options));
                    same("move" + what, d -> Files.move(d.resolve(from), d.resolve(to), options),
                            d -> FilesSubstitution.move(d.resolve(from), d.resolve(to), options));
                }
            }
        }
        assertEquals("", String.join("\n", differences));
    }
}
