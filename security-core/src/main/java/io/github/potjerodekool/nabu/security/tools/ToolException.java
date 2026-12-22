package io.github.potjerodekool.nabu.security.tools;

/** A tool cannot be installed or run; the message says why (and never contains a secret). */
public final class ToolException extends RuntimeException {

    public ToolException(final String message) {
        super(message);
    }
}
