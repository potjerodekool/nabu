package io.github.potjerodekool.nabu.security.sbom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;

/**
 * Sets the {@code pin} lines of a {@code nabu.lock} and touches nothing else of it. The file is checked with {@link LockReader} first and after, so that a
 * lock that cannot be read is never changed and one that was changed can still be read. The result is what {@code LockFile} of the build writes for the same
 * pins (a test in the build module compares them): {@code format 2} with the sorted pins after it when there are pins, {@code format 1} without; a lock that records the graph stays {@code format 3}.
 */
public final class LockPins {

    private LockPins() {
    }

    /** Replaces the pins of the lock by these (the same pin twice is one). */
    public static void write(final Path lock, final Collection<LockedPin> pins) throws IOException {
        LockReader.read(lock);   // refuses a lock that is not one
        final var sorted = new TreeSet<>(pins);
        final var out = new ArrayList<String>();
        final var lines = Files.readAllLines(lock, StandardCharsets.UTF_8);
        // a lock that records the graph stays format 3, with or without pins
        final var graph = lines.stream().anyMatch(l -> l.strip().startsWith("by "));
        // and one with marketplace plugins stays format 4
        final var plugins = lines.stream().anyMatch(l -> l.strip().startsWith("plugin "));
        for (final String raw : lines) {
            final var line = raw.strip();
            if (line.startsWith("pin ") || line.equals("pin")) {
                continue;
            }
            if (line.startsWith("format ")) {
                out.add("format " + (plugins ? "4" : graph ? "3" : sorted.isEmpty() ? "1" : "2"));
                sorted.forEach(p -> out.add("pin " + p.group() + " " + p.fingerprint()));
                continue;
            }
            out.add(raw);
        }
        final var temp = lock.resolveSibling(lock.getFileName() + ".part");
        try {
            Files.writeString(temp, String.join("\n", out) + "\n", StandardCharsets.UTF_8);
            LockReader.read(temp);
            Files.move(temp, lock, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** The pins of the lock with this one added; a pin that is there already changes nothing. */
    public static List<LockedPin> with(final List<LockedPin> pins, final LockedPin pin) {
        final var all = new TreeSet<>(pins);
        all.add(pin);
        return List.copyOf(all);
    }
}
