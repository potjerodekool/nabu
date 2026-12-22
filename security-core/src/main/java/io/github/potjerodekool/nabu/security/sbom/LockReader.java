package io.github.potjerodekool.nabu.security.sbom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads {@code nabu.lock}, format 1: {@code module <name>}, {@code declared <sha256>} and {@code artifact
 * <group:artifact:version[:classifier][@extension]> <scope> <sha256>} lines. The file is written by {@code nabu build}; a test in the
 * build module writes a lock with the build's own class and reads it back here, so that the two do not drift apart.
 */
public final class LockReader {

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

    private LockReader() {
    }

    public static List<LockedModule> read(final Path file) {
        final List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        }
        final var result = new ArrayList<LockedModule>();
        String name = null;
        String declared = null;
        List<LockedArtifact> artifacts = null;
        boolean format = false;
        int number = 0;
        for (final String raw : lines) {
            number++;
            final var line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final var where = file.getFileName() + ":" + number + ": ";
            final var p = line.split("\\s+");
            switch (p[0]) {
                case "format" -> {
                    if (p.length != 2 || !p[1].equals("1")) {
                        throw new SbomException(where + "unknown format (this nabu reads format 1): " + line);
                    }
                    format = true;
                }
                case "module" -> {
                    if (name != null) {
                        result.add(new LockedModule(name, declared, artifacts));
                    }
                    if (p.length != 2) {
                        throw new SbomException(where + "expected: module <name>");
                    }
                    name = p[1];
                    declared = null;
                    artifacts = new ArrayList<>();
                }
                case "declared" -> {
                    if (name == null || p.length != 2 || !SHA.matcher(p[1]).matches()) {
                        throw new SbomException(where + "expected: declared <sha256> after a module line");
                    }
                    declared = p[1];
                }
                case "artifact" -> {
                    if (name == null || p.length != 4 || !SHA.matcher(p[3]).matches()) {
                        throw new SbomException(where + "expected: artifact <group:artifact:version[:classifier][@extension]> <scope> <sha256>");
                    }
                    artifacts.add(artifact(p[1], p[2], p[3], where));
                }
                default -> throw new SbomException(where + "unknown line: " + line);
            }
        }
        if (name != null) {
            result.add(new LockedModule(name, declared, artifacts));
        }
        if (!format) {
            throw new SbomException(file.getFileName() + ": the line \"format 1\" is missing");
        }
        return result;
    }

    private static LockedArtifact artifact(final String coordinates, final String scope, final String sha256, final String where) {
        var text = coordinates;
        var extension = "jar";
        final int at = text.indexOf('@');
        if (at >= 0) {
            extension = text.substring(at + 1);
            text = text.substring(0, at);
        }
        final var parts = text.split(":");
        if ((parts.length != 3 && parts.length != 4) || extension.isEmpty()) {
            throw new SbomException(where + "bad coordinates: " + coordinates);
        }
        return new LockedArtifact(parts[0], parts[1], parts[2], parts.length == 4 ? parts[3] : null, extension, scope, sha256);
    }
}
