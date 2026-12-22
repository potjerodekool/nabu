package io.github.potjerodekool.nabu.security.policy;

import java.nio.file.Path;

/** A policy file that cannot be used: the message names the file (and the key). */
public final class PolicyException extends RuntimeException {

    private final transient Path file;

    public PolicyException(final Path file, final String message) {
        super((file == null ? "" : file + ": ") + message);
        this.file = file;
    }

    /** The file, or null if the problem is not in one file. */
    public Path file() {
        return file;
    }
}
