package io.github.potjerodekool.nabu.build;

/** The build of a module stops here; the message says why and where. */
public class BuildException extends RuntimeException {

    public BuildException(final String message) {
        super(message);
    }

    public BuildException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
