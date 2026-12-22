package io.github.potjerodekool.nabu.security;

/**
 * Where a finding is: a path (relative to the project, with {@code /}) and a line (0 if there is none). The {@linkplain
 * SecurityFinding#fingerprint() fingerprint} uses the path and not the line, so that a finding stays the same finding when code above it moves.
 */
public record Location(String path, int line) {

    public Location {
        if (path == null) {
            throw new IllegalArgumentException("path");
        }
        if (line < 0) {
            throw new IllegalArgumentException("line " + line);
        }
    }

    /** A location without a line. */
    public static Location of(final String path) {
        return new Location(path, 0);
    }

    public boolean hasLine() {
        return line > 0;
    }

    @Override
    public String toString() {
        return hasLine() ? path + ":" + line : path;
    }
}
