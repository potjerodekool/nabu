package io.github.potjerodekool.tools;

import java.nio.file.Path;

/** A project file that cannot be read or does not make sense; the message starts with the name of the file. */
public class ProjectException extends RuntimeException {

    public ProjectException(final Path file, final String message) {
        super(file + ": " + message);
    }

    public ProjectException(final String message) {
        super(message);
    }
}
