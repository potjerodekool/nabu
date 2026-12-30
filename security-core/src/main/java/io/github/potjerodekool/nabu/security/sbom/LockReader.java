package io.github.potjerodekool.nabu.security.sbom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Reads {@code nabu.lock}; format 3 adds {@code by <module|coordinates>} lines under an artifact (who asks for it). Format 1: {@code module <name>}, {@code declared <sha256>} and {@code artifact
 * <group:artifact:version[:classifier][@extension]> <scope> <sha256>} lines, and (format 2) {@code pin <groupId> <fingerprint>} lines before the first
 * module: the full fingerprint of the OpenPGP key that may sign what a group publishes (#289). The file is written by {@code nabu build}; a test in the
 * build module writes a lock with the build's own class and reads it back here, so that the two do not drift apart.
 */
public final class LockReader {

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{40}");

    private LockReader() {
    }

    public static List<LockedModule> read(final Path file) {
        return parse(file).modules();
    }

    /** The pins of the lock, sorted by group and fingerprint; none for a lock of format 1. */
    public static List<LockedPin> readPins(final Path file) {
        return parse(file).pins();
    }

    /** A {@code plugin} line: a plugin of a marketplace. */
    public record LockedPlugin(String id, String version, String source, String location, String url, String key, String sha256) {
    }

    /** The {@code plugin} lines of the lock. */
    public static List<LockedPlugin> readPlugins(final Path file) {
        return parse(file).plugins();
    }

    private record Parsed(List<LockedModule> modules, List<LockedPin> pins, List<LockedPlugin> plugins) {
    }

    private static Parsed parse(final Path file) {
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
        final var pins = new java.util.TreeSet<LockedPin>();
        final var plugins = new ArrayList<LockedPlugin>();
        int formatVersion = 0;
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
                    if (p.length != 2 || !(p[1].equals("1") || p[1].equals("2") || p[1].equals("3") || p[1].equals("4"))) {
                        throw new SbomException(where + "unknown format (this nabu reads format 1 to 4): " + line);
                    }
                    format = true;
                    formatVersion = Integer.parseInt(p[1]);
                }
                case "pin" -> {
                    if (formatVersion < 2 || name != null) {
                        throw new SbomException(where + "a pin needs \"format 2\" or later and goes before the first module: " + line);
                    }
                    if (p.length != 3 || !GROUP.matcher(p[1]).matches() || !FINGERPRINT.matcher(p[2]).matches()) {
                        throw new SbomException(where + "expected: pin <groupId> <fingerprint: 40 lower case hexadecimal characters>");
                    }
                    if (!pins.add(new LockedPin(p[1], p[2]))) {
                        throw new SbomException(where + "this pin is there twice: " + line);
                    }
                }
                case "plugin" -> {
                    // the marketplace plugins of the build (format 4); what they consist of is in the artifact lines of the modules
                    if (formatVersion < 4 || name != null || p.length != 8 || !SHA.matcher(p[7]).matches()) {
                        throw new SbomException(where + "expected, in format 4 and before the first module: plugin <id> <version> <maven|github> <location> <url> <key> <sha256>");
                    }
                    plugins.add(new LockedPlugin(p[1], p[2], p[3], p[4], p[5], p[6], p[7]));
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
                case "by" -> {
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || p.length != 2) {
                        throw new SbomException(where + "expected: by <module|group:artifact:version> after an artifact line of format 3");
                    }
                    final var last = artifacts.removeLast();
                    final var by = new ArrayList<>(last.by());
                    by.add(p[1].equals("module") ? p[1] : artifact(p[1], "compile", "", where).purl());
                    artifacts.add(new LockedArtifact(last.groupId(), last.artifactId(), last.version(), last.classifier(), last.extension(),
                            last.scope(), last.sha256(), by, last.licenses(), last.supplier()));
                }
                case "license" -> {
                    final var l = line.split("\\s+", 3);
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || l.length != 3) {
                        throw new SbomException(where + "expected: license <url|-> <name|-> after an artifact line of format 3");
                    }
                    final var last = artifacts.removeLast();
                    final var licenses = new ArrayList<>(last.licenses());
                    licenses.add(new License(l[2].equals("-") ? null : l[2], l[1].equals("-") ? null : l[1]));
                    artifacts.add(new LockedArtifact(last.groupId(), last.artifactId(), last.version(), last.classifier(), last.extension(),
                            last.scope(), last.sha256(), last.by(), licenses, last.supplier()));
                }
                case "supplier" -> {
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || p.length < 2) {
                        throw new SbomException(where + "expected: supplier <name> after an artifact line of format 3");
                    }
                    final var last = artifacts.removeLast();
                    artifacts.add(new LockedArtifact(last.groupId(), last.artifactId(), last.version(), last.classifier(), last.extension(),
                            last.scope(), last.sha256(), last.by(), last.licenses(), line.split("\\s+", 2)[1]));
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
        return new Parsed(result, List.copyOf(pins), List.copyOf(plugins));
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
