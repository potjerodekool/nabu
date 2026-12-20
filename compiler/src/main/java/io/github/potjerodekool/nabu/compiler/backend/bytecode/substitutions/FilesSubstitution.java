package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ListDirectoryStream;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ReaderCloser;
import io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.SimpleFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * The common {@code java.nio.file.Files} methods on top of {@code java.io.File}. The JDK's own
 * implementation needs the NIO natives of the platform ({@code sun.nio.fs.WindowsNativeDispatcher}
 * and friends), which a native executable does not have. Each method here replaces the
 * {@code Files} method with the same name and descriptor (see {@link JavaSubstitutions}); the
 * {@code Path} is converted with {@code toFile()}; a path of another file system (zip) goes to its provider in the
 * methods that read. Links, file attributes, file channels,
 * {@code walk} and {@code list} are not covered. Written for bytecode lowering: no string
 * concatenation with {@code +} and no lambdas.
 */
public final class FilesSubstitution {

    private FilesSubstitution() {
    }

    // ---- tests

    public static boolean exists(final Path path, final LinkOption... options) {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return path.getFileSystem().provider().exists(path, options);
        }
        return path.toFile().exists();
    }

    public static boolean notExists(final Path path, final LinkOption... options) {
        return !path.toFile().exists();
    }

    public static boolean isRegularFile(final Path path, final LinkOption... options) {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            try {
                return path.getFileSystem().provider()
                        .readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, options).isRegularFile();
            } catch (final IOException e) {
                return false;
            }
        }
        return path.toFile().isFile();
    }

    public static boolean isDirectory(final Path path, final LinkOption... options) {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            try {
                return path.getFileSystem().provider()
                        .readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, options).isDirectory();
            } catch (final IOException e) {
                return false;
            }
        }
        return path.toFile().isDirectory();
    }

    public static boolean isReadable(final Path path) {
        return path.toFile().canRead();
    }

    public static boolean isWritable(final Path path) {
        return path.toFile().canWrite();
    }

    public static boolean isExecutable(final Path path) {
        return path.toFile().canExecute();
    }

    public static boolean isHidden(final Path path) throws IOException {
        return path.toFile().isHidden();
    }

    public static boolean isSymbolicLink(final Path path) {
        return false;
    }

    public static long size(final Path path) throws IOException {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return path.getFileSystem().provider()
                    .readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class).size();
        }
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        return file.length();
    }

    // ---- reading

    public static InputStream newInputStream(final Path path, final OpenOption... options) throws IOException {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return path.getFileSystem().provider().newInputStream(path, options);
        }
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        try {
            return new FileInputStream(file);
        } catch (final FileNotFoundException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    public static byte[] readAllBytes(final Path path) throws IOException {
        final InputStream in = newInputStream(path);
        try {
            return in.readAllBytes();
        } finally {
            in.close();
        }
    }

    public static String readString(final Path path) throws IOException {
        return new String(readAllBytes(path), StandardCharsets.UTF_8);
    }

    public static String readString(final Path path, final Charset cs) throws IOException {
        return new String(readAllBytes(path), cs);
    }

    public static BufferedReader newBufferedReader(final Path path) throws IOException {
        return newBufferedReader(path, StandardCharsets.UTF_8);
    }

    public static BufferedReader newBufferedReader(final Path path, final Charset cs) throws IOException {
        return new BufferedReader(new InputStreamReader(newInputStream(path), cs));
    }

    public static List<String> readAllLines(final Path path) throws IOException {
        return readAllLines(path, StandardCharsets.UTF_8);
    }

    public static List<String> readAllLines(final Path path, final Charset cs) throws IOException {
        final BufferedReader reader = newBufferedReader(path, cs);
        try {
            final List<String> lines = new ArrayList<String>();
            String line = reader.readLine();
            while (line != null) {
                lines.add(line);
                line = reader.readLine();
            }
            return lines;
        } finally {
            reader.close();
        }
    }

    public static java.util.stream.Stream<String> lines(final Path path) throws IOException {
        return lines(path, StandardCharsets.UTF_8);
    }

    public static java.util.stream.Stream<String> lines(final Path path, final Charset cs) throws IOException {
        final BufferedReader reader = newBufferedReader(path, cs);
        return reader.lines().onClose(new ReaderCloser(reader));
    }

    public static java.util.stream.Stream<Path> list(final Path dir) throws IOException {
        if (dir.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            final DirectoryStream<Path> stream = dir.getFileSystem().provider().newDirectoryStream(dir,
                    new io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.AcceptAllPaths());
            final List<Path> entries = new ArrayList<Path>();
            for (final Path entry : stream) {
                entries.add(entry);
            }
            stream.close();
            return entries.stream();
        }
        final File file = dir.toFile();
        if (!file.isDirectory()) {
            throw new NoSuchFileException(dir.toString());
        }
        final List<Path> entries = new ArrayList<Path>();
        final String[] names = file.list();
        if (names != null) {
            for (final String name : names) {
                entries.add(dir.resolve(name));
            }
        }
        return entries.stream();
    }

    public static DirectoryStream<Path> newDirectoryStream(final Path dir) throws IOException {
        if (dir.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return dir.getFileSystem().provider().newDirectoryStream(dir,
                    new io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.AcceptAllPaths());
        }
        final File file = dir.toFile();
        if (!file.isDirectory()) {
            throw new NoSuchFileException(dir.toString());
        }
        final List<Path> entries = new ArrayList<Path>();
        final String[] names = file.list();
        if (names != null) {
            for (final String name : names) {
                entries.add(dir.resolve(name));
            }
        }
        return new ListDirectoryStream(entries);
    }

    public static DirectoryStream<Path> newDirectoryStream(final Path dir,
            final DirectoryStream.Filter<? super Path> filter) throws IOException {
        if (dir.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return dir.getFileSystem().provider().newDirectoryStream(dir, filter);
        }
        final File file = dir.toFile();
        if (!file.isDirectory()) {
            throw new NoSuchFileException(dir.toString());
        }
        final List<Path> entries = new ArrayList<Path>();
        final String[] names = file.list();
        if (names != null) {
            for (final String name : names) {
                final Path entry = dir.resolve(name);
                if (filter.accept(entry)) {
                    entries.add(entry);
                }
            }
        }
        return new ListDirectoryStream(entries);
    }

    public static java.util.stream.Stream<Path> walk(final Path start, final java.nio.file.FileVisitOption... options)
            throws IOException {
        return walk(start, Integer.MAX_VALUE, options);
    }

    public static java.util.stream.Stream<Path> walk(final Path start, final int maxDepth,
                                                     final java.nio.file.FileVisitOption... options) throws IOException {
        if (!start.toFile().exists()) {
            throw new NoSuchFileException(start.toString());
        }
        // Depth first, in the order of Files.walk: a directory before its entries. An explicit stack, because a
        // helper method of this class would not be copied into Files.
        final List<Path> found = new ArrayList<Path>();
        final List<Path> pending = new ArrayList<Path>();
        final List<Integer> depths = new ArrayList<Integer>();
        pending.add(start);
        depths.add(0);
        while (!pending.isEmpty()) {
            final int last = pending.size() - 1;
            final Path path = pending.remove(last);
            final int depth = depths.remove(last);
            found.add(path);
            final File file = path.toFile();
            if (depth < maxDepth && file.isDirectory()) {
                final String[] names = file.list();
                if (names != null) {
                    for (int k = names.length - 1; k >= 0; k--) {
                        pending.add(path.resolve(names[k]));
                        depths.add(depth + 1);
                    }
                }
            }
        }
        return found.stream();
    }

    public static java.nio.file.attribute.FileTime getLastModifiedTime(final Path path, final LinkOption... options)
            throws IOException {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return path.getFileSystem().provider()
                    .readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, options).lastModifiedTime();
        }
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        return java.nio.file.attribute.FileTime.fromMillis(file.lastModified());
    }

    public static java.nio.channels.SeekableByteChannel newByteChannel(final Path path, final OpenOption... options)
            throws IOException {
        return io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ChannelSupport.open(path, options);
    }

    public static java.nio.channels.SeekableByteChannel newByteChannel(final Path path,
            final java.util.Set<? extends OpenOption> options, final FileAttribute<?>... attrs) throws IOException {
        return io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.ChannelSupport.open(path, options);
    }

    @SuppressWarnings("unchecked")
    public static <A extends java.nio.file.attribute.BasicFileAttributes> A readAttributes(final Path path,
            final Class<A> type, final LinkOption... options) throws IOException {
        if (path.getFileSystem() != java.nio.file.FileSystems.getDefault()) {
            return path.getFileSystem().provider().readAttributes(path, type, options);
        }
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        return (A) new SimpleFileAttributes(file.length(), file.lastModified(), file.isDirectory(), file.isFile())
                .dos(!file.canWrite(), file.isHidden());
    }

    public static java.nio.file.FileStore getFileStore(final Path path) throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        return new io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.SimpleFileStore(file);
    }

    public static Path setLastModifiedTime(final Path path, final java.nio.file.attribute.FileTime time)
            throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        file.setLastModified(time.toMillis());
        return path;
    }

    public static java.nio.file.attribute.UserPrincipal getOwner(final Path path, final LinkOption... options)
            throws IOException {
        if (!path.toFile().exists()) {
            throw new NoSuchFileException(path.toString());
        }
        return new io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.SimpleUserPrincipal(
                System.getProperty("user.name"));
    }

    /** The attributes of {@code readAttributes(path, "...")}: size, the times, the kinds and the DOS flags. */
    public static Object getAttribute(final Path path, final String attribute, final LinkOption... options)
            throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        final int colon = attribute.indexOf(':');
        final String name = colon >= 0 ? attribute.substring(colon + 1) : attribute;
        if (name.equals("size")) {
            return Long.valueOf(file.length());
        } else if (name.equals("lastModifiedTime") || name.equals("lastAccessTime") || name.equals("creationTime")) {
            return java.nio.file.attribute.FileTime.fromMillis(file.lastModified());
        } else if (name.equals("isDirectory")) {
            return Boolean.valueOf(file.isDirectory());
        } else if (name.equals("isRegularFile")) {
            return Boolean.valueOf(file.isFile());
        } else if (name.equals("isSymbolicLink") || name.equals("isOther") || name.equals("archive")
                || name.equals("system")) {
            return Boolean.FALSE;
        } else if (name.equals("readonly")) {
            return Boolean.valueOf(!file.canWrite());
        } else if (name.equals("hidden")) {
            return Boolean.valueOf(file.isHidden());
        }
        throw new IllegalArgumentException(name.concat(" not recognized"));
    }

    public static Path setAttribute(final Path path, final String attribute, final Object value,
                                    final LinkOption... options) throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        final int colon = attribute.indexOf(':');
        final String name = colon >= 0 ? attribute.substring(colon + 1) : attribute;
        if (name.equals("lastModifiedTime")) {
            file.setLastModified(((java.nio.file.attribute.FileTime) value).toMillis());
        } else if (name.equals("readonly")) {
            if (((Boolean) value).booleanValue()) {
                file.setReadOnly();
            } else {
                file.setWritable(true);
            }
        } else if (!(name.equals("lastAccessTime") || name.equals("creationTime") || name.equals("hidden")
                || name.equals("archive") || name.equals("system"))) {
            throw new IllegalArgumentException(name.concat(" not recognized"));
        }
        return path;
    }

    /** The content type from the extension (the JDK asks the registry or a mime.types file). */
    public static String probeContentType(final Path path) throws IOException {
        final Path fileName = path.getFileName();
        if (fileName == null) {
            return null;
        }
        final String name = fileName.toString();
        final int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return null;
        }
        final String ext = name.substring(dot + 1).toLowerCase();
        switch (ext) {
            case "txt": case "text": case "log": return "text/plain";
            case "html": case "htm": return "text/html";
            case "css": return "text/css";
            case "csv": return "text/csv";
            case "js": return "text/javascript";
            case "md": return "text/markdown";
            case "json": return "application/json";
            case "xml": return "application/xml";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "gz": return "application/gzip";
            case "jar": return "application/java-archive";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "svg": return "image/svg+xml";
            case "mp3": return "audio/mpeg";
            case "mp4": return "video/mp4";
            default: return null;
        }
    }

    public static boolean isSameFile(final Path path, final Path path2) throws IOException {
        return path.toFile().getCanonicalPath().equals(path2.toFile().getCanonicalPath());
    }

    // ---- writing

    public static OutputStream newOutputStream(final Path path, final OpenOption... options) throws IOException {
        final File file = path.toFile();
        boolean append = false;
        boolean createNew = false;
        boolean create = options.length == 0;
        for (final OpenOption option : options) {
            if (option == StandardOpenOption.APPEND) {
                append = true;
            } else if (option == StandardOpenOption.CREATE_NEW) {
                createNew = true;
            } else if (option == StandardOpenOption.CREATE) {
                create = true;
            }
        }
        if (createNew && file.exists()) {
            throw new FileAlreadyExistsException(path.toString());
        }
        if (!create && !createNew && !file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        try {
            return new FileOutputStream(file, append);
        } catch (final FileNotFoundException e) {
            throw new NoSuchFileException(path.toString());
        }
    }

    public static Path write(final Path path, final byte[] bytes, final OpenOption... options) throws IOException {
        final OutputStream out = newOutputStream(path, options);
        try {
            out.write(bytes, 0, bytes.length);
        } finally {
            out.close();
        }
        return path;
    }

    public static Path writeString(final Path path, final CharSequence csq, final OpenOption... options)
            throws IOException {
        return write(path, csq.toString().getBytes(StandardCharsets.UTF_8), options);
    }

    public static Path writeString(final Path path, final CharSequence csq, final Charset cs,
                                   final OpenOption... options) throws IOException {
        return write(path, csq.toString().getBytes(cs), options);
    }

    public static BufferedWriter newBufferedWriter(final Path path, final OpenOption... options) throws IOException {
        return newBufferedWriter(path, StandardCharsets.UTF_8, options);
    }

    public static BufferedWriter newBufferedWriter(final Path path, final Charset cs, final OpenOption... options)
            throws IOException {
        return new BufferedWriter(new OutputStreamWriter(newOutputStream(path, options), cs));
    }

    public static Path write(final Path path, final Iterable<? extends CharSequence> lines, final Charset cs,
                             final OpenOption... options) throws IOException {
        final BufferedWriter writer = newBufferedWriter(path, cs, options);
        try {
            for (final CharSequence line : lines) {
                writer.append(line);
                writer.newLine();
            }
        } finally {
            writer.close();
        }
        return path;
    }

    public static Path write(final Path path, final Iterable<? extends CharSequence> lines,
                             final OpenOption... options) throws IOException {
        return write(path, lines, StandardCharsets.UTF_8, options);
    }

    // ---- creating and deleting

    public static Path createFile(final Path path, final FileAttribute<?>... attrs) throws IOException {
        final File file = path.toFile();
        if (file.exists()) {
            throw new FileAlreadyExistsException(path.toString());
        }
        if (!file.createNewFile()) {
            throw new IOException(path.toString());
        }
        return path;
    }

    public static Path createDirectory(final Path dir, final FileAttribute<?>... attrs) throws IOException {
        final File file = dir.toFile();
        if (file.exists()) {
            throw new FileAlreadyExistsException(dir.toString());
        }
        if (!file.mkdir()) {
            throw new NoSuchFileException(dir.toString());
        }
        return dir;
    }

    public static Path createDirectories(final Path dir, final FileAttribute<?>... attrs) throws IOException {
        final File file = dir.toFile();
        if (file.isDirectory()) {
            return dir;
        }
        if (file.exists()) {
            throw new FileAlreadyExistsException(dir.toString());
        }
        if (!file.mkdirs()) {
            throw new IOException(dir.toString());
        }
        return dir;
    }

    public static void delete(final Path path) throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        if (!file.delete()) {
            if (file.isDirectory()) {
                throw new DirectoryNotEmptyException(path.toString());
            }
            throw new IOException(path.toString());
        }
    }

    public static boolean deleteIfExists(final Path path) throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            return false;
        }
        delete(path);
        return true;
    }

    // ---- copying and moving

    private static boolean replaceExisting(final CopyOption[] options) {
        for (final CopyOption option : options) {
            if (option == StandardCopyOption.REPLACE_EXISTING) {
                return true;
            }
        }
        return false;
    }

    public static Path copy(final Path source, final Path target, final CopyOption... options) throws IOException {
        final File to = target.toFile();
        if (to.exists() && !replaceExisting(options)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        final InputStream in = newInputStream(source);
        try {
            final OutputStream out = new FileOutputStream(to);
            try {
                // not transferTo: FileInputStream would use a FileChannel
                final byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        return target;
    }

    public static Path move(final Path source, final Path target, final CopyOption... options) throws IOException {
        final File from = source.toFile();
        final File to = target.toFile();
        if (!from.exists()) {
            throw new NoSuchFileException(source.toString());
        }
        if (to.exists()) {
            if (!replaceExisting(options)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            to.delete();
        }
        if (!from.renameTo(to)) {
            throw new IOException(source.toString());
        }
        return target;
    }
}
