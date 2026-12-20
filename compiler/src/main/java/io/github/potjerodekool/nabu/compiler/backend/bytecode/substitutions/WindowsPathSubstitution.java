package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import java.io.File;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * {@code WindowsPath.toRealPath} and {@code toUri} need the native path functions of the JDK; here they resolve through
 * {@code java.io.File}. The class implements {@code Path} only so that {@code this} has the right type; the
 * body is copied into {@code sun.nio.fs.WindowsPath} (see {@link JavaSubstitutions}).
 */
public abstract class WindowsPathSubstitution implements Path {

    public Path toRealPath(final LinkOption... options) throws IOException {
        final File file = toFile();
        if (!file.exists()) {
            throw new NoSuchFileException(toString());
        }
        return file.getCanonicalFile().toPath();
    }

    /** The JDK asks the native attributes whether this is a directory, whose URI ends in a slash. */
    public java.net.URI toUri() {
        final java.net.URI uri = toFile().getAbsoluteFile().toURI();
        try {
            // file:///path, as Path writes it; File writes file:/path
            return new java.net.URI("file", "", uri.getPath(), null);
        } catch (final java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
