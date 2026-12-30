package io.github.potjerodekool.nabu.build;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Changes one line of a {@code [plugins]} or {@code [plugin-management]} table and leaves the rest of the file as it is, comments too.
 * An entry that is written in another way (a sub-table, a value over several lines) is left to the user.
 */
final class TomlEdit {

    private TomlEdit() {
    }

    /** Adds {@code "key" = { version = "..." }} at the end of the table, which is made when the file has none. */
    static String add(final String text, final String table, final String key, final String version) {
        final List<String> lines = lines(text);
        final String entry = "\"" + key + "\" = { version = \"" + version + "\" }";
        final int header = header(lines, table);
        if (header < 0) {
            if (!lines.isEmpty() && !lines.getLast().isBlank()) {
                lines.add("");
            }
            lines.add("[" + table + "]");
            lines.add(entry);
        } else {
            int after = header;
            for (int i = header + 1; i < lines.size() && !lines.get(i).strip().startsWith("["); i++) {
                final String line = lines.get(i).strip();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    after = i;
                }
            }
            lines.add(after + 1, entry);
        }
        return String.join("\n", lines) + "\n";
    }

    /** The text with the version of the entry replaced, or null when the entry is not one line with that version. */
    static String setVersion(final String text, final String table, final String key, final String old, final String version) {
        final List<String> lines = lines(text);
        final int i = entry(lines, table, key);
        if (i < 0) {
            return null;
        }
        final Matcher matcher = Pattern.compile("(\\bversion\\s*=\\s*[\"'])" + Pattern.quote(old) + "([\"'])").matcher(lines.get(i));
        if (!matcher.find()) {
            return null;
        }
        lines.set(i, lines.get(i).substring(0, matcher.start()) + matcher.group(1) + version + matcher.group(2) + lines.get(i).substring(matcher.end()));
        return String.join("\n", lines) + "\n";
    }

    /** The text without the entry, or null when there is no such line. */
    static String remove(final String text, final String table, final String key) {
        final List<String> lines = lines(text);
        final int i = entry(lines, table, key);
        if (i < 0) {
            return null;
        }
        lines.remove(i);
        return String.join("\n", lines) + "\n";
    }

    static String read(final Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new BuildException("cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    static void write(final Path file, final String text) {
        try {
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new BuildException("cannot write " + file + ": " + e.getMessage(), e);
        }
    }

    private static List<String> lines(final String text) {
        return new ArrayList<>(Arrays.asList(text.split("\\R")));
    }

    private static int header(final List<String> lines, final String table) {
        final Pattern pattern = Pattern.compile("\\s*\\[\\s*" + Pattern.quote(table) + "\\s*]\\s*(#.*)?");
        for (int i = 0; i < lines.size(); i++) {
            if (pattern.matcher(lines.get(i)).matches()) {
                return i;
            }
        }
        return -1;
    }

    private static int entry(final List<String> lines, final String table, final String key) {
        final int header = header(lines, table);
        if (header < 0) {
            return -1;
        }
        final String quoted = Pattern.quote(key);
        // a bare key has no dot or colon
        final Pattern pattern = Pattern.compile("\\s*(\"" + quoted + "\"|'" + quoted + "'" + (key.matches("[A-Za-z0-9_-]+") ? "|" + quoted : "") + ")\\s*=.*");
        for (int i = header + 1; i < lines.size() && !lines.get(i).strip().startsWith("["); i++) {
            if (pattern.matcher(lines.get(i)).matches()) {
                return i;
            }
        }
        return -1;
    }
}
