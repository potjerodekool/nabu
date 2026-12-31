package io.github.potjerodekool.nabu.security.audit;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The audit log, {@code ~/.nabu/security/audit.jsonl}: one JSON object per line, only ever appended to, and hash-chained: every line holds the
 * SHA-256 of the line before it, so that a line that is changed or taken out in the middle is seen by {@link #verify()}.
 *
 * <p>The chain makes changes visible, it does not prevent them: who owns the file can delete it, cut lines off its end or write it anew. To see
 * that, keep the hash of the last line (that {@code nabu security audit verify} prints) somewhere else. No secrets, file contents or source
 * code are written.
 */
public final class AuditLog {

    private static final String START = "0".repeat(64);

    /** A lock of a file is held by the process, not the thread, so threads of one process wait here. */
    private static final Object APPEND = new Object();

    private final Path file;

    public AuditLog(final Path nabuHome) {
        this.file = nabuHome.resolve("security").resolve("audit.jsonl");
    }

    public Path file() {
        return file;
    }

    /** One event: its kind and what is said about it, in that order. */
    public record Event(String kind, Map<String, Object> details) {
    }

    /** What {@link #verify()} found: the number of lines, the hash of the last one, and what is wrong (empty if the chain is whole). */
    public record Verification(int lines, String head, List<String> problems) {
    }

    /** Appends the events, chained to what is there. */
    public void append(final Instant now, final List<Event> events) throws IOException {
        if (events.isEmpty()) {
            return;
        }
        Files.createDirectories(file.getParent());
        synchronized (APPEND) {
            try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 var ignored = channel.lock()) {
                final var there = ByteBuffer.allocate(Math.toIntExact(channel.size()));
                while (there.hasRemaining() && channel.read(there) >= 0) {
                    // until the whole file is read
                }
                final var text = new String(there.array(), StandardCharsets.UTF_8);
                final var lines = lines(text);
                var previous = lines.isEmpty() ? START : sha256(lines.getLast());
                int number = lines.size();
                // a line that was cut off (a process that was killed) stays a line of its own, so that verify names it
                final var added = new StringBuilder(text.isEmpty() || text.endsWith("\n") ? "" : "\n");
                for (final var event : events) {
                    final var entry = new LinkedHashMap<String, Object>();
                    entry.put("seq", ++number);
                    entry.put("time", now.toString());
                    entry.put("event", event.kind());
                    entry.putAll(event.details());
                    entry.put("previous", previous);
                    // a string never holds a line break as it is, so the breaks of the writer can be taken out
                    final var line = Json.write(entry).replaceAll("\n\\s*", "");
                    added.append(line).append('\n');
                    previous = sha256(line);
                }
                final var bytes = ByteBuffer.wrap(added.toString().getBytes(StandardCharsets.UTF_8));
                channel.position(channel.size());
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
            }
        }
    }

    /**
     * An event for every policy file of which the hash is not the one that was last written for that file: the first time it is seen, and every
     * time that it has changed since.
     */
    public List<Event> changedFiles(final List<Path> files) throws IOException {
        final var last = new LinkedHashMap<String, String>();
        if (Files.exists(file)) {
            for (final var line : lines(Files.readString(file, StandardCharsets.UTF_8))) {
                try {
                    final var entry = JsonReader.object(JsonReader.parse(line));
                    if ("policy-file".equals(entry.get("event"))) {
                        last.put((String) entry.get("path"), (String) entry.get("sha256"));
                    }
                } catch (final RuntimeException e) {
                    // a line that cannot be read is for verify to name
                }
            }
        }
        final var events = new ArrayList<Event>();
        for (final var policy : files) {
            final var path = policy.toAbsolutePath().normalize().toString();
            final var hash = sha256(Files.readAllBytes(policy));
            if (!hash.equals(last.get(path))) {
                final var details = new LinkedHashMap<String, Object>();
                details.put("path", path);
                details.put("sha256", hash);
                events.add(new Event("policy-file", details));
            }
        }
        return events;
    }

    public Verification verify() throws IOException {
        final var problems = new ArrayList<String>();
        final var lines = Files.exists(file) ? lines(Files.readString(file, StandardCharsets.UTF_8)) : List.<String>of();
        var previous = START;
        for (int i = 0; i < lines.size(); i++) {
            final var line = lines.get(i);
            try {
                final var entry = JsonReader.object(JsonReader.parse(line));
                if (!previous.equals(entry.get("previous"))) {
                    problems.add("line " + (i + 1) + " does not follow the line before it: a line was changed, taken out or put in here");
                }
            } catch (final RuntimeException e) {
                problems.add("line " + (i + 1) + " cannot be read");
            }
            previous = sha256(line);
        }
        return new Verification(lines.size(), previous, problems);
    }

    public static String sha256(final String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final NoSuchAlgorithmException e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }

    private static List<String> lines(final String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        return List.of((text.endsWith("\n") ? text.substring(0, text.length() - 1) : text).split("\n", -1));
    }
}
