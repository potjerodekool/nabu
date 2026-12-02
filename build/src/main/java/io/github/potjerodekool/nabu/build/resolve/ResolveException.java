package io.github.potjerodekool.nabu.build.resolve;

/** Something that stops the resolution of the dependencies; the message says what, and where. */
public class ResolveException extends RuntimeException {

    public ResolveException(final String message) {
        super(message);
    }

    public ResolveException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
