package io.github.potjerodekool.nabu.compiler.client;

import java.nio.file.Files;
import java.io.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Client for lightweight compiler daemon
 * Uses custom TCP binary protocol
 */
public class LightweightClient {
    /** The daemon only listens on the loopback address (IPv4), so the client connects to exactly that. */
    private static final byte[] HOST = {127, 0, 0, 1};
    private static final int DEFAULT_PORT = 9876;
    private static final int CONNECT_TIMEOUT_MS = 2000;
    /** Something else than the daemon may listen on the port, and never answer. */
    private static final int PING_TIMEOUT_MS = 5000;

    private final int port;

    public LightweightClient() {
        this(DEFAULT_PORT);
    }

    public LightweightClient(final int port) {
        this.port = port;
    }

    private Socket connect(final int readTimeoutMs) throws IOException {
        final var socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(HOST), port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(readTimeoutMs);
        } catch (final IOException e) {
            socket.close();
            throw e;
        }
        return socket;
    }

    private void performAction(final Action consumer) throws IOException {
        try (final Socket socket = connect(0)) {
            final var out = new DataOutputStream(socket.getOutputStream());
            final var in = new DataInputStream(socket.getInputStream());
            consumer.apply(in, out);
        }
    }

    private <R> R performAction(final ActionWithResult<R> consumer) throws IOException {
        return performAction(consumer, 0);
    }

    private <R> R performAction(final ActionWithResult<R> consumer,
                                final int readTimeoutMs) throws IOException {
        try (final Socket socket = connect(readTimeoutMs)) {
            final var out = new DataOutputStream(socket.getOutputStream());
            final var in = new DataInputStream(socket.getInputStream());
            // The token of the daemon of this port; without the file there is no daemon of this user to talk to.
            out.write(Files.readAllBytes(Protocol.tokenFile(port)));
            return consumer.apply(in, out);
        }
    }

    public boolean ping() throws IOException {
        return pingMessage().isPresent();
    }

    /**
     * @return The identity of the daemon (the text after {@code PONG }, set by whoever started the daemon with
     * {@code -Dnabu.daemon.id}), or empty if the daemon did not answer with success.
     */
    public java.util.Optional<String> pingMessage() throws IOException {
        return performAction((in, out) -> {
            // Send PING command
            out.writeByte(Protocol.CMD_PING);
            out.flush();

            // read response
            byte status = in.readByte();
            int length = in.readInt();
            byte[] data = new byte[length];
            in.readFully(data);

            if (status != Protocol.STATUS_SUCCESS) {
                return java.util.Optional.<String>empty();
            }

            final var message = new String(data, StandardCharsets.UTF_8);
            return java.util.Optional.of(message.startsWith("PONG ") ? message.substring("PONG ".length()) : message);
        }, PING_TIMEOUT_MS);
    }

    public Status compile(final Map<String, String> compilerOptions,
                        final Consumer<DaemonEvent> listener) throws IOException {
        return performAction((in, out) -> {
            // Send COMPILE command
            out.writeByte(Protocol.CMD_COMPILE);

            // Het aantal opties eerst, dan per optie "key value" als UTF.
            out.writeInt(compilerOptions.size());

            //Set compiler options.
            for (final var compileOption : compilerOptions.entrySet()) {
                final var key = compileOption.getKey();
                final var value = compileOption.getValue();
                final var option = String.format("%s %s", key, value);
                // Not writeUTF: that is limited to 64 KB, and a class path of a big project is longer.
                final var bytes = option.getBytes(StandardCharsets.UTF_8);
                out.writeInt(bytes.length);
                out.write(bytes);
            }
            out.flush();

            // Read streaming response
            return readStreamingResponse(in, listener);
        });
    }

    public void shutdown() throws IOException {
        performAction((in, out) -> {
            out.writeByte(Protocol.CMD_SHUTDOWN);
            out.flush();

            byte status = in.readByte();
            int length = in.readInt();
            byte[] data = new byte[length];
            in.readFully(data);

            System.out.println(new String(data, StandardCharsets.UTF_8));
        });
    }

    private Status readStreamingResponse(final DataInputStream in,
                                       final Consumer<DaemonEvent> listener) throws IOException {
        boolean readResponses = true;
        Status resultStatus = Status.END;

        do {
            byte type = in.readByte();

            if (type >= Protocol.STATUS_SUCCESS && type <= Protocol.STATUS_END) {
                final var status = sendStatusEvent(type, in, listener);
                if (status == Status.END || status == Status.ERROR) {
                    readResponses = false;
                }
                resultStatus = status;
            } else if (type == Protocol.BYTECODE_GENERATED) {
                sendBytecodeGenerated(in, listener);
            } else if (type >= Protocol.DIAGNOSTIC_ERROR && type <= Protocol.DIAGNOSTIC_OTHER) {
                sendDiagnostic(type, in, listener);
            }
        } while (readResponses);

        return resultStatus;
    }

    private Status sendStatusEvent(final int type,
                                   final DataInputStream in,
                                   final Consumer<DaemonEvent> listener) throws IOException {
        int length = in.readInt();
        byte[] data = new byte[length];
        in.readFully(data);
        final var message = new String(data);
        final Status status;

        status = switch (type) {
            case Protocol.STATUS_SUCCESS -> Status.SUCCESS;
            case Protocol.STATUS_ERROR -> Status.ERROR;
            case Protocol.STATUS_COMPILE_STARTED -> Status.STREAMING;
            case Protocol.STATUS_END -> Status.END;
            default -> null;
        };

        try {
            listener.accept(new StatusEvent(status, message));
        } catch (final Throwable ignored) {
        }
        return status;
    }

    private void sendDiagnostic(final int type,
                                final DataInputStream in,
                                final Consumer<DaemonEvent> listener) throws IOException {
        final var fileName = readData(in);
        final var message = readData(in);
        final var lineNumber = in.readInt();
        final var columnNumber = in.readInt();

        final var kind = switch (type) {
            case Protocol.DIAGNOSTIC_ERROR -> DiagnosticEvent.Kind.ERROR;
            case Protocol.DIAGNOSTIC_WARN -> DiagnosticEvent.Kind.WARN;
            case Protocol.DIAGNOSTIC_MANDATORY_WARNING -> DiagnosticEvent.Kind.MANDATORY_WARNING;
            case Protocol.DIAGNOSTIC_NOTE -> DiagnosticEvent.Kind.NOTE;
            default -> DiagnosticEvent.Kind.OTHER;
        };

        listener.accept(new DiagnosticEvent(kind, fileName, message, lineNumber, columnNumber));
    }

    private void sendBytecodeGenerated(final DataInputStream in,
                                       final Consumer<DaemonEvent> listener) throws IOException {
        final var sourceFileName = readData(in);
        final var classFileName = readData(in);
        final var className = readData(in);

        listener.accept(new ByteCodeEvent(sourceFileName, classFileName, className));
    }

    private String readData(final DataInputStream in) throws IOException {
        final var length = in.readInt();
        final var data = new byte[length];
        in.readFully(data);
        return new String(data);
    }

}
