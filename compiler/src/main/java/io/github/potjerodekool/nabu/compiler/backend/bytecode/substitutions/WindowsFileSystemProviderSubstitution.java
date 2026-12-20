package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.spi.FileSystemProvider;

/**
 * {@code WindowsFileSystemProvider.checkAccess} opens the file and reads its security descriptor through natives that a
 * native executable does not have; here it asks {@code java.io.File}. The zip file system checks its file this way.
 * The body is copied into {@code sun.nio.fs.WindowsFileSystemProvider} (see {@link JavaSubstitutions}).
 */
public abstract class WindowsFileSystemProviderSubstitution extends FileSystemProvider {

    @Override
    public void checkAccess(final Path path, final AccessMode... modes) throws IOException {
        final File file = path.toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(path.toString());
        }
        for (final AccessMode mode : modes) {
            if (mode == AccessMode.WRITE && !file.canWrite()) {
                throw new AccessDeniedException(path.toString());
            }
        }
    }
}
