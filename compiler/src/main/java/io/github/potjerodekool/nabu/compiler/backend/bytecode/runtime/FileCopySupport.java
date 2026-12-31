package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * {@code Files.copy} and {@code Files.move} on top of {@code java.io.File}, with the results of the JDK. Not in
 * {@code FilesSubstitution}: a copied body calls the JDK class it is in, so it cannot have helpers of its own.
 */
public final class FileCopySupport {

    private FileCopySupport() {
    }

    /** A directory is copied without its entries. */
    public static Path copy(final Path source, final Path target, final CopyOption... options) throws IOException {
        if (!Files.exists(source)) {
            throw new NoSuchFileException(source.toString());
        }
        final File to = target.toFile();
        if (isSameFile(source, to)) {
            return target;
        }
        removeTarget(target, to, options);
        if (Files.isDirectory(source)) {
            if (!to.mkdir()) {
                throw new NoSuchFileException(target.toString());
            }
            return target;
        }
        // the input stream of the source, which may be in a zip file
        final InputStream in = Files.newInputStream(source);
        try {
            final OutputStream out;
            try {
                out = new FileOutputStream(to);
            } catch (final FileNotFoundException e) {
                throw new NoSuchFileException(target.toString());
            }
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
        if (isSameFile(source, to)) {
            return target;
        }
        removeTarget(target, to, options);
        if (!from.renameTo(to)) {
            if (!to.getAbsoluteFile().getParentFile().isDirectory()) {
                throw new NoSuchFileException(target.toString());
            }
            throw new IOException(source.toString());
        }
        return target;
    }

    private static boolean isSameFile(final Path source, final File target) throws IOException {
        return source.getFileSystem() == FileSystems.getDefault() && target.exists()
                && source.toFile().getCanonicalPath().equals(target.getCanonicalPath());
    }

    /** What is at the target goes, if the options say so and it is not a directory with entries. */
    private static void removeTarget(final Path target, final File to, final CopyOption[] options) throws IOException {
        if (!to.exists()) {
            return;
        }
        boolean replace = false;
        for (final CopyOption option : options) {
            replace |= option == StandardCopyOption.REPLACE_EXISTING;
        }
        if (!replace) {
            throw new FileAlreadyExistsException(target.toString());
        }
        if (!to.delete()) {
            throw to.isDirectory() ? new DirectoryNotEmptyException(target.toString())
                    : new IOException(target.toString());
        }
    }
}
