package io.github.potjerodekool.nabu.debug;

public record SourceLocation(
        String file,
        int    line,
        int    column,
        /* The message of the NullPointerException of the instruction at this location; null when the
         * backend words it itself. */
        String nullMessage
) {
    public static final SourceLocation UNKNOWN = new SourceLocation("<onbekend>", 0, 0);

    public SourceLocation(final String file, final int line, final int column) {
        this(file, line, column, null);
    }

    public SourceLocation withNullMessage(final String message) {
        return new SourceLocation(file, line, column, message);
    }

    public boolean isKnown() { return line > 0; }

    @Override
    public String toString() { return file + ":" + line + ":" + column; }
}
