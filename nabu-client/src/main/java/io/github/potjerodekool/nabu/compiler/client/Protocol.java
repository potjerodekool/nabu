package io.github.potjerodekool.nabu.compiler.client;

public final class Protocol {

    // Commands
    public static final byte CMD_COMPILE = 0x01;
    public static final byte CMD_PING = 0x02;
    public static final byte CMD_SHUTDOWN = 0x03;

    // Diagnostic
    public static final byte DIAGNOSTIC_ERROR = 0x10;
    public static final byte DIAGNOSTIC_WARN = 0x11;
    public static final byte DIAGNOSTIC_MANDATORY_WARNING = 0x12;
    public static final byte DIAGNOSTIC_NOTE = 0x13;
    public static final byte DIAGNOSTIC_OTHER = 0x14;

    public static final byte BYTECODE_GENERATED = 0x20;

    //Status
    public static final byte STATUS_SUCCESS = 0x30;
    public static final byte STATUS_ERROR = 0x31;
    public static final byte STATUS_COMPILE_STARTED = 0x32;
    public static final byte STATUS_END = 0x33;

    /** The number of bytes of the token that a client sends before its command. */
    public static final int TOKEN_SIZE = 32;

    /**
     * Where the daemon of a port keeps its token: a file of the user who started it ({@code ~/.nabu}, or the directory of {@code -Dnabu.daemon.tokenDir}).
     * Whoever can read it may use the daemon, which compiles with the rights of that user.
     */
    public static java.nio.file.Path tokenFile(final int port) {
        final var directory = System.getProperty("nabu.daemon.tokenDir");
        return (directory != null ? java.nio.file.Path.of(directory) : java.nio.file.Path.of(System.getProperty("user.home"), ".nabu"))
                .resolve("daemon-" + port + ".token");
    }

    private Protocol() {
    }
}
