package io.github.potjerodekool.nabu.nativeimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The places of a differences report ({@code <name>.differences.txt}, see the native backend), each as its code and subject: a heading is
 * {@code # NABU-N001 (2) ...}, a subject is a line of its own, and the lines of who calls it are indented.
 */
final class Differences {

    private Differences() {
    }

    /** The places of a report; empty if there is no file (the backend writes none when there is nothing to say). */
    static Set<String> read(final Path report) throws IOException {
        final Set<String> places = new LinkedHashSet<>();
        if (!Files.isRegularFile(report)) {
            return places;
        }
        String code = null;
        for (final String line : Files.readAllLines(report, StandardCharsets.UTF_8)) {
            if (line.startsWith("# NABU-")) {
                code = line.substring(2).split(" ", 2)[0];
            } else if (code != null && !line.isBlank() && !line.startsWith("#") && !Character.isWhitespace(line.charAt(0))) {
                places.add(code + " " + line);
            }
        }
        return places;
    }
}
