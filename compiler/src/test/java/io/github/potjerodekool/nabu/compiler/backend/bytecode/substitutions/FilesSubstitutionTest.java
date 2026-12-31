package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                            + (Files.isDirectory(file) ? "/" : "=" + Files.readString(file, StandardCharsets.ISO_8859_1));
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

    private static final LinkOption[] NO_LINKS = {};

    @Test
    void attributes() throws IOException {
        final var time = FileTime.fromMillis(1_000_000_000_000L);
        for (final String name : List.of("a.txt", "empty", "missing")) {
            same("isReadable " + name, d -> Files.isReadable(d.resolve(name)),
                    d -> FilesSubstitution.isReadable(d.resolve(name)));
            same("isWritable " + name, d -> Files.isWritable(d.resolve(name)),
                    d -> FilesSubstitution.isWritable(d.resolve(name)));
            same("isHidden " + name, d -> !name.equals("missing") && Files.isHidden(d.resolve(name)),
                    d -> !name.equals("missing") && FilesSubstitution.isHidden(d.resolve(name)));
            same("isSymbolicLink " + name, d -> Files.isSymbolicLink(d.resolve(name)),
                    d -> FilesSubstitution.isSymbolicLink(d.resolve(name)));
            same("lastModifiedTime " + name, d -> {
                Files.setLastModifiedTime(d.resolve(name), time);
                return Files.getLastModifiedTime(d.resolve(name)).toMillis();
            }, d -> {
                FilesSubstitution.setLastModifiedTime(d.resolve(name), time);
                return FilesSubstitution.getLastModifiedTime(d.resolve(name)).toMillis();
            });
            same("readAttributes " + name, d -> describe(Files.readAttributes(d.resolve(name),
                            BasicFileAttributes.class)),
                    d -> describe(FilesSubstitution.readAttributes(d.resolve(name), BasicFileAttributes.class)));
            same("getOwner " + name, d -> Files.getOwner(d.resolve(name)) != null,
                    d -> FilesSubstitution.getOwner(d.resolve(name)) != null);
            same("getFileStore " + name, d -> Files.getFileStore(d.resolve(name)).getTotalSpace() > 0,
                    d -> FilesSubstitution.getFileStore(d.resolve(name)).getTotalSpace() > 0);
            for (final String attribute : List.of("size", "basic:size", "isDirectory", "isRegularFile",
                    "isSymbolicLink", "isOther", "nothing")) {
                // the size of a directory differs between systems
                // the JDK looks at the name of an attribute before it looks at the file
                if (!(name.equals("empty") && attribute.endsWith("size"))
                        && !(name.equals("missing") && attribute.equals("nothing"))) {
                    same("getAttribute " + attribute + " " + name,
                            d -> Files.getAttribute(d.resolve(name), attribute),
                            d -> FilesSubstitution.getAttribute(d.resolve(name), attribute));
                }
            }
        }
        for (final String attribute : List.of("lastModifiedTime", "basic:lastModifiedTime")) {
            same("setAttribute " + attribute, d -> {
                Files.setAttribute(d.resolve("a.txt"), attribute, time);
                return Files.getLastModifiedTime(d.resolve("a.txt")).toMillis();
            }, d -> {
                FilesSubstitution.setAttribute(d.resolve("a.txt"), attribute, time);
                return ((FileTime) FilesSubstitution.getAttribute(d.resolve("a.txt"), "lastModifiedTime")).toMillis();
            });
        }
        same("setAttribute of an unknown name", d -> Files.setAttribute(d.resolve("a.txt"), "nothing", time),
                d -> FilesSubstitution.setAttribute(d.resolve("a.txt"), "nothing", time));
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void readOnly() throws IOException {
        final Path file = directory().resolve("a.txt");
        FilesSubstitution.setAttribute(file, "dos:readonly", true);
        assertFalse(file.toFile().canWrite());
        assertEquals(Boolean.TRUE, FilesSubstitution.getAttribute(file, "dos:readonly"));
        assertTrue(FilesSubstitution.readAttributes(file, DosFileAttributes.class).isReadOnly());
        FilesSubstitution.setAttribute(file, "dos:readonly", false);
        assertTrue(file.toFile().canWrite());
        assertEquals(Boolean.FALSE, FilesSubstitution.getAttribute(file, "dos:readonly"));
    }

    private static String describe(final BasicFileAttributes attributes) {
        return (attributes.isRegularFile() ? "file " + attributes.size() : "") + attributes.isDirectory()
                + attributes.isSymbolicLink() + attributes.isOther();
    }

    private static String names(final Path dir, final Stream<Path> paths) {
        try (paths) {
            return paths.map(path -> dir.relativize(path).toString().replace(File.separatorChar, '/'))
                    .sorted().collect(Collectors.joining(","));
        }
    }

    private static String names(final Path dir, final DirectoryStream<Path> paths) throws IOException {
        try (paths) {
            return names(dir, StreamSupport.stream(paths.spliterator(), false));
        }
    }

    @Test
    void listing() throws IOException {
        final DirectoryStream.Filter<Path> textFiles = path -> path.toString().endsWith(".txt");
        for (final String name : List.of("full", "empty", "", "a.txt", "missing")) {
            same("list " + name, d -> names(d, Files.list(d.resolve(name))),
                    d -> names(d, FilesSubstitution.list(d.resolve(name))));
            same("newDirectoryStream " + name, d -> names(d, Files.newDirectoryStream(d.resolve(name))),
                    d -> names(d, FilesSubstitution.newDirectoryStream(d.resolve(name))));
            same("filtered " + name, d -> names(d, Files.newDirectoryStream(d.resolve(name), textFiles)),
                    d -> names(d, FilesSubstitution.newDirectoryStream(d.resolve(name), textFiles)));
            same("walk " + name, d -> names(d, Files.walk(d.resolve(name))),
                    d -> names(d, FilesSubstitution.walk(d.resolve(name))));
        }
        for (final int depth : new int[]{0, 1, 2}) {
            same("walk to " + depth, d -> names(d, Files.walk(d, depth)),
                    d -> names(d, FilesSubstitution.walk(d, depth)));
        }
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void readingText() throws IOException {
        final var latin = StandardCharsets.ISO_8859_1;
        for (final String name : List.of("a.txt", "missing")) {
            same("readString " + name, d -> Files.readString(d.resolve(name), latin),
                    d -> FilesSubstitution.readString(d.resolve(name), latin));
            same("readAllLines " + name, d -> Files.readAllLines(d.resolve(name), latin),
                    d -> FilesSubstitution.readAllLines(d.resolve(name), latin));
            same("newBufferedReader " + name, d -> {
                try (var reader = Files.newBufferedReader(d.resolve(name))) {
                    return reader.readLine();
                }
            }, d -> {
                try (var reader = FilesSubstitution.newBufferedReader(d.resolve(name))) {
                    return reader.readLine();
                }
            });
            same("lines " + name, d -> {
                try (var lines = Files.lines(d.resolve(name))) {
                    return lines.collect(Collectors.joining(","));
                }
            }, d -> {
                try (var lines = FilesSubstitution.lines(d.resolve(name))) {
                    return lines.collect(Collectors.joining(","));
                }
            });
        }
        final var types = Map.ofEntries(
                Map.entry("TXT", "text/plain"),
                Map.entry("text", "text/plain"),
                Map.entry("log", "text/plain"),
                Map.entry("html", "text/html"),
                Map.entry("htm", "text/html"),
                Map.entry("css", "text/css"),
                Map.entry("csv", "text/csv"),
                Map.entry("js", "text/javascript"),
                Map.entry("md", "text/markdown"),
                Map.entry("json", "application/json"),
                Map.entry("xml", "application/xml"),
                Map.entry("pdf", "application/pdf"),
                Map.entry("zip", "application/zip"),
                Map.entry("gz", "application/gzip"),
                Map.entry("jar", "application/java-archive"),
                Map.entry("png", "image/png"),
                Map.entry("jpg", "image/jpeg"),
                Map.entry("jpeg", "image/jpeg"),
                Map.entry("gif", "image/gif"),
                Map.entry("svg", "image/svg+xml"),
                Map.entry("mp3", "audio/mpeg"),
                Map.entry("mp4", "video/mp4"));
        for (final var type : types.entrySet()) {
            assertEquals(type.getValue(), FilesSubstitution.probeContentType(Path.of("a." + type.getKey())));
        }
        assertEquals("text/plain", FilesSubstitution.probeContentType(Path.of(".txt")));
        assertNull(FilesSubstitution.probeContentType(Path.of("a.nothing")));
        assertNull(FilesSubstitution.probeContentType(Path.of("txt")));
        assertEquals("text/plain", FilesSubstitution.probeContentType(Path.of("dir.d/a.TXT")));
        assertNull(FilesSubstitution.probeContentType(Path.of("").toAbsolutePath().getRoot()));
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void writingText() throws IOException {
        final var latin = StandardCharsets.ISO_8859_1;
        for (final String name : List.of("a.txt", "missing")) {
            same("writeString " + name, d -> Files.writeString(d.resolve(name), "é", latin),
                    d -> FilesSubstitution.writeString(d.resolve(name), "é", latin));
            same("write lines " + name, d -> Files.write(d.resolve(name), List.of("é"), latin),
                    d -> FilesSubstitution.write(d.resolve(name), List.of("é"), latin));
            same("newBufferedWriter " + name, d -> {
                try (var writer = Files.newBufferedWriter(d.resolve(name))) {
                    writer.write("written");
                }
                return null;
            }, d -> {
                try (var writer = FilesSubstitution.newBufferedWriter(d.resolve(name))) {
                    writer.write("written");
                }
                return null;
            });
            same("newOutputStream " + name, d -> {
                try (var out = Files.newOutputStream(d.resolve(name))) {
                    out.write('x');
                }
                return null;
            }, d -> {
                try (var out = FilesSubstitution.newOutputStream(d.resolve(name))) {
                    out.write('x');
                }
                return null;
            });
            same("newByteChannel " + name, d -> {
                try (var channel = Files.newByteChannel(d.resolve(name))) {
                    return channel.size();
                }
            }, d -> {
                try (var channel = FilesSubstitution.newByteChannel(d.resolve(name))) {
                    return channel.size();
                }
            });
            final var options = Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE);
            same("newByteChannel to write " + name, d -> {
                try (var channel = Files.newByteChannel(d.resolve(name), options)) {
                    return channel.position();
                }
            }, d -> {
                try (var channel = FilesSubstitution.newByteChannel(d.resolve(name), options)) {
                    return channel.position();
                }
            });
        }
        assertEquals("", String.join("\n", differences));
    }

    @Test
    void anotherFileSystem() throws IOException {
        final Path zip = temp.resolve("files.zip");
        try (FileSystem files = FileSystems.newFileSystem(zip, Map.of("create", "true"))) {
            Files.createDirectory(files.getPath("/dir"));
            Files.writeString(files.getPath("/dir/a.txt"), "zipped\n");
        }
        try (FileSystem files = FileSystems.newFileSystem(zip)) {
            final Path dir = files.getPath("/dir");
            final Path file = files.getPath("/dir/a.txt");
            assertTrue(FilesSubstitution.exists(file));
            assertFalse(FilesSubstitution.exists(files.getPath("/missing")));
            assertTrue(FilesSubstitution.isDirectory(dir));
            assertFalse(FilesSubstitution.isDirectory(file));
            assertFalse(FilesSubstitution.isDirectory(files.getPath("/missing")));
            assertTrue(FilesSubstitution.isRegularFile(file));
            assertFalse(FilesSubstitution.isRegularFile(dir));
            assertFalse(FilesSubstitution.isRegularFile(files.getPath("/missing")));
            assertEquals(7, FilesSubstitution.size(file));
            assertEquals("zipped\n", FilesSubstitution.readString(file));
            assertEquals(Files.getLastModifiedTime(file), FilesSubstitution.getLastModifiedTime(file));
            assertEquals(7, FilesSubstitution.readAttributes(file, BasicFileAttributes.class, NO_LINKS).size());
            assertEquals("dir/a.txt", names(files.getPath("/"), FilesSubstitution.list(dir)));
            assertEquals("dir/a.txt", names(files.getPath("/"), FilesSubstitution.newDirectoryStream(dir)));
            assertEquals("", names(files.getPath("/"), FilesSubstitution.newDirectoryStream(dir, path -> false)));
        }
    }

    @Test
    void aHiddenFileIsHidden() throws IOException {
        // hidden by its name, and on Windows by its attribute
        final Path file = Files.writeString(temp.resolve(".hidden"), "");
        if (File.separatorChar == '\\') {
            Files.setAttribute(file, "dos:hidden", true);
        }
        assertTrue(FilesSubstitution.isHidden(file));
    }

    @Test
    void settingGivesThePath() throws IOException {
        final Path file = directory().resolve("a.txt");
        final var time = FileTime.fromMillis(1_000_000_000_000L);
        assertEquals(file, FilesSubstitution.setLastModifiedTime(file, time));
        assertEquals(file, FilesSubstitution.setAttribute(file, "lastModifiedTime", time));
    }

    @Test
    void differentFilesAreNotTheSame() throws IOException {
        final Path dir = directory();
        assertFalse(FilesSubstitution.isSameFile(dir.resolve("a.txt"), dir.resolve("b.txt")));
    }

    @Test
    void theSourceOfACopyIsClosed() throws IOException {
        // Windows does not delete a file that is open
        final Path dir = directory();
        FilesSubstitution.copy(dir.resolve("a.txt"), dir.resolve("copy"));
        Files.delete(dir.resolve("a.txt"));
        Files.delete(dir.resolve("copy"));
    }
}
