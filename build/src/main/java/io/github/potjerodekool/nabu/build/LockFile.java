package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.License;
import io.github.potjerodekool.nabu.build.resolve.MavenCoordinates;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code nabu.lock}: for every module of the workspace the artifacts that were resolved for it, in class path order, with their SHA-256.
 * With the file there is no pom to read and no version to choose: the build gets exactly these, and refuses a jar whose hash differs.
 *
 * <pre>
 * # nabu.lock: written by nabu build. Commit it.
 * format 1
 *
 * module com.example.core
 * declared 5c1e...
 * artifact com.google.guava:guava:32.1.3-jre compile 6d4e...
 * by module
 * artifact org.example:lib:1.0:sources@jar runtime 91af...
 * </pre>
 *
 * The {@code by} lines under an artifact say who asks for it: {@code module} (the module declares it) or the coordinates of an artifact of the same entry
 * that does. {@code license <url|-> <name|->} and {@code supplier <name>} lines say what the POM of the artifact (or a parent) says about it, as it was
 * written. A lock with any of them says {@code format 3}; a lock of an earlier format has none until it is resolved again ({@code --update}).
 *
 * {@code declared} is the hash of what the module asks for (its dependencies and repositories): when module.toml changes it, the lock is
 * out of date.
 *
 * <p><b>Pins</b> (Nabu Secure, #289): {@code pin <groupId> <fingerprint>} lines, before the first module, say which key may sign what a group
 * publishes: the full fingerprint (40 lower case hexadecimal characters) of its primary OpenPGP key. A group may have several (a key that is
 * replaced). The group is matched exactly ({@code org.apache} does not cover {@code org.apache.commons}). Pins are not part of
 * {@code declared}: they do not change what is resolved. A lock with pins says {@code format 2}, so that an older Nabu refuses it by the format
 * instead of by an unknown line; a lock without pins is written exactly as before ({@code format 1}). The build keeps the pins of the lock when
 * it writes it; only the key command of Nabu Secure adds or removes one.
 */
final class LockFile {

    record Artifact(MavenCoordinates coordinates, String scope, String sha256, List<String> by, List<License> licenses, String supplier) {

        Artifact(final MavenCoordinates coordinates, final String scope, final String sha256, final List<String> by) {
            this(coordinates, scope, sha256, by, List.of(), null);
        }

        /** An artifact of which it is not recorded who asks for it (a lock of before format 3). */
        Artifact(final MavenCoordinates coordinates, final String scope, final String sha256) {
            this(coordinates, scope, sha256, List.of());
        }

        String format() {
            final var c = coordinates;
            return "artifact " + c.groupId() + ":" + c.artifactId() + ":" + c.version() + (c.classifier() != null ? ":" + c.classifier() : "")
                    + (c.extension().equals("jar") ? "" : "@" + c.extension()) + " " + scope + " " + sha256
                    + by.stream().map(asked -> "\nby " + asked).collect(java.util.stream.Collectors.joining())
                    + licenses.stream().map(l -> "\nlicense " + (l.url() == null || l.url().contains(" ") ? "-" : l.url()) + " "
                            + (l.name() == null ? "-" : l.name())).collect(java.util.stream.Collectors.joining())
                    + (supplier == null ? "" : "\nsupplier " + supplier);
        }
    }

    record ModuleLock(String name, String declared, List<Artifact> artifacts) {
    }

    /** A key that may sign what a group publishes: the group, and the full fingerprint of the primary key. */
    record Pin(String group, String fingerprint) implements Comparable<Pin> {

        Pin {
            if (!GROUP.matcher(group).matches()) {
                throw new IllegalArgumentException("not a group id: " + group);
            }
            if (!FINGERPRINT.matcher(fingerprint).matches()) {
                throw new IllegalArgumentException("not a full fingerprint (40 lower case hexadecimal characters): " + fingerprint);
            }
        }

        @Override
        public int compareTo(final Pin other) {
            final int byGroup = group.compareTo(other.group);
            return byGroup != 0 ? byGroup : fingerprint.compareTo(other.fingerprint);
        }

        String format() {
            return "pin " + group + " " + fingerprint;
        }
    }

    /**
     * A plugin of a marketplace id: where it was found the first time, and the key that signed it (trust on first use). For a Maven source
     * {@code location} is {@code groupId:artifactId}, {@code url} the repository and {@code key} the fingerprint of the OpenPGP key; for a GitHub
     * release {@code location} is {@code owner/repo}, {@code url} the zip and {@code key} an {@code ed25519:} key. {@code sha256} is that of the
     * plugin jar or of the zip.
     */
    record LockedPlugin(String id, String version, String source, String location, String url, String key, String sha256) {

        String format() {
            return "plugin " + id + " " + version + " " + source + " " + location + " " + url + " " + key + " " + sha256;
        }
    }

    static final String NAME = "nabu.lock";
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]*");
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{40}");

    private final List<ModuleLock> modules;
    private final List<Pin> pins;
    private final List<LockedPlugin> plugins;

    LockFile(final List<ModuleLock> modules) {
        this(modules, List.of());
    }

    LockFile(final List<ModuleLock> modules, final java.util.Collection<Pin> pins) {
        this(modules, pins, List.of());
    }

    private LockFile(final List<ModuleLock> modules, final java.util.Collection<Pin> pins, final java.util.Collection<LockedPlugin> plugins) {
        this.plugins = plugins.stream().sorted(java.util.Comparator.comparing(LockedPlugin::id).thenComparing(LockedPlugin::version)).toList();
        this.modules = List.copyOf(modules);
        this.pins = List.copyOf(new java.util.TreeSet<>(pins));
    }

    static LockFile empty() {
        return new LockFile(List.of());
    }

    /** The pins, sorted by group and fingerprint. */
    List<Pin> pins() {
        return pins;
    }

    /** The fingerprints that are pinned for a group (exactly this group id), sorted. */
    List<String> pinsOf(final String group) {
        return pins.stream().filter(p -> p.group().equals(group)).map(Pin::fingerprint).toList();
    }

    /** A lock with these pins and nothing else changed (the pins that it had are replaced; the same pin twice is one). */
    LockFile withPins(final java.util.Collection<Pin> newPins) {
        return new LockFile(modules, newPins, plugins);
    }

    /** The marketplace plugins, sorted by id and version. */
    List<LockedPlugin> plugins() {
        return plugins;
    }

    LockedPlugin plugin(final String id, final String version) {
        return plugins.stream().filter(p -> p.id().equals(id) && p.version().equals(version)).findFirst().orElse(null);
    }

    LockFile withPlugins(final java.util.Collection<LockedPlugin> newPlugins) {
        return new LockFile(modules, pins, newPlugins);
    }

    /** A lock without these entries of modules. */
    LockFile without(final java.util.function.Predicate<ModuleLock> drop) {
        return new LockFile(modules.stream().filter(drop.negate()).toList(), pins, plugins);
    }

    List<ModuleLock> modules() {
        return modules;
    }

    ModuleLock module(final String name) {
        return modules.stream().filter(m -> m.name().equals(name)).findFirst().orElse(null);
    }

    /** A lock with this module's entry set (an existing entry is replaced where it was, a new one goes last). */
    LockFile with(final ModuleLock lock) {
        final List<ModuleLock> result = new ArrayList<>();
        boolean replaced = false;
        for (final ModuleLock m : modules) {
            if (m.name().equals(lock.name())) {
                result.add(lock);
                replaced = true;
            } else {
                result.add(m);
            }
        }
        if (!replaced) {
            result.add(lock);
        }
        return new LockFile(result, pins, plugins);
    }

    private String formatVersion() {
        if (!plugins.isEmpty()) {
            return "4";
        }
        if (modules.stream().flatMap(m -> m.artifacts().stream()).anyMatch(a -> !a.by().isEmpty() || !a.licenses().isEmpty() || a.supplier() != null)) {
            return "3";
        }
        return pins.isEmpty() ? "1" : "2";
    }

    String format() {
        final StringBuilder sb = new StringBuilder("# nabu.lock: written by nabu build. Commit it.\nformat ").append(formatVersion()).append('\n');
        pins.forEach(p -> sb.append(p.format()).append('\n'));
        plugins.forEach(p -> sb.append(p.format()).append('\n'));
        for (final ModuleLock m : modules) {
            sb.append("\nmodule ").append(m.name()).append("\ndeclared ").append(m.declared()).append('\n');
            m.artifacts().forEach(a -> sb.append(a.format()).append('\n'));
        }
        return sb.toString();
    }

    static LockFile read(final Path file) {
        final List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new BuildException("cannot read " + file + ": " + e.getMessage(), e);
        }
        final List<ModuleLock> result = new ArrayList<>();
        String name = null;
        String declared = null;
        List<Artifact> artifacts = null;
        final java.util.TreeSet<Pin> pins = new java.util.TreeSet<>();
        final List<LockedPlugin> plugins = new ArrayList<>();
        int formatVersion = 0;
        boolean format = false;
        int number = 0;
        for (final String raw : lines) {
            number++;
            final String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final String where = file.getFileName() + ":" + number + ": ";
            final String[] p = line.split("\\s+");
            switch (p[0]) {
                case "format" -> {
                    if (p.length != 2 || !(p[1].equals("1") || p[1].equals("2") || p[1].equals("3") || p[1].equals("4"))) {
                        throw new BuildException(where + "unknown format (this nabu reads format 1 to 4): " + line);
                    }
                    format = true;
                    formatVersion = Integer.parseInt(p[1]);
                }
                case "pin" -> {
                    if (formatVersion < 2 || name != null) {
                        throw new BuildException(where + "a pin needs \"format 2\" or later and goes before the first module: " + line);
                    }
                    if (p.length != 3 || !GROUP.matcher(p[1]).matches() || !FINGERPRINT.matcher(p[2]).matches()) {
                        throw new BuildException(where + "expected: pin <groupId> <fingerprint: 40 lower case hexadecimal characters>");
                    }
                    if (!pins.add(new Pin(p[1], p[2]))) {
                        throw new BuildException(where + "this pin is there twice: " + line);
                    }
                }
                case "plugin" -> {
                    if (formatVersion < 4 || name != null || p.length != 8 || !SHA.matcher(p[7]).matches()) {
                        throw new BuildException(where + "expected, in format 4 and before the first module: plugin <id> <version> <maven|github> <location> <url> <key> <sha256>");
                    }
                    plugins.add(new LockedPlugin(p[1], p[2], p[3], p[4], p[5], p[6], p[7]));
                }
                case "module" -> {
                    finish(result, name, declared, artifacts, where);
                    if (p.length != 2) {
                        throw new BuildException(where + "expected: module <name>");
                    }
                    name = p[1];
                    declared = null;
                    artifacts = new ArrayList<>();
                }
                case "declared" -> {
                    if (name == null || p.length != 2 || !SHA.matcher(p[1]).matches()) {
                        throw new BuildException(where + "expected: declared <sha256> after a module line");
                    }
                    declared = p[1];
                }
                case "artifact" -> {
                    if (name == null || p.length != 4 || !SHA.matcher(p[3]).matches()) {
                        throw new BuildException(where + "expected: artifact <group:artifact:version[:classifier][@extension]> <scope> <sha256>");
                    }
                    artifacts.add(new Artifact(parseCoordinates(p[1], where), p[2], p[3]));
                }
                case "by" -> {
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || p.length != 2) {
                        throw new BuildException(where + "expected: by <module|group:artifact:version> after an artifact line of format 3");
                    }
                    final Artifact last = artifacts.removeLast();
                    final List<String> by = new ArrayList<>(last.by());
                    by.add(p[1].equals("module") ? p[1] : parseCoordinates(p[1], where).toString());
                    artifacts.add(new Artifact(last.coordinates(), last.scope(), last.sha256(), List.copyOf(by), last.licenses(), last.supplier()));
                }
                case "license" -> {
                    final String[] l = line.split("\\s+", 3);
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || l.length != 3) {
                        throw new BuildException(where + "expected: license <url|-> <name|-> after an artifact line of format 3");
                    }
                    final Artifact last = artifacts.removeLast();
                    final List<License> licenses = new ArrayList<>(last.licenses());
                    licenses.add(new License(l[2].equals("-") ? null : l[2], l[1].equals("-") ? null : l[1]));
                    artifacts.add(new Artifact(last.coordinates(), last.scope(), last.sha256(), last.by(), List.copyOf(licenses), last.supplier()));
                }
                case "supplier" -> {
                    if (formatVersion < 3 || artifacts == null || artifacts.isEmpty() || p.length < 2) {
                        throw new BuildException(where + "expected: supplier <name> after an artifact line of format 3");
                    }
                    final Artifact last = artifacts.removeLast();
                    artifacts.add(new Artifact(last.coordinates(), last.scope(), last.sha256(), last.by(), last.licenses(),
                            line.split("\\s+", 2)[1]));
                }
                default -> throw new BuildException(where + "not understood: " + line);
            }
        }
        finish(result, name, declared, artifacts, file.getFileName() + ": ");
        if (!format) {
            throw new BuildException(file.getFileName() + ": the line \"format 1\" is missing");
        }
        return new LockFile(result, pins, plugins);
    }

    private static void finish(final List<ModuleLock> result, final String name, final String declared, final List<Artifact> artifacts,
                               final String where) {
        if (name == null) {
            return;
        }
        if (declared == null) {
            throw new BuildException(where + "module " + name + " has no declared line");
        }
        result.add(new ModuleLock(name, declared, List.copyOf(artifacts)));
    }

    private static MavenCoordinates parseCoordinates(final String text, final String where) {
        try {
            final int at = text.indexOf('@');
            final String extension = at >= 0 ? text.substring(at + 1) : "jar";
            final String[] p = (at >= 0 ? text.substring(0, at) : text).split(":");
            if (p.length < 3 || p.length > 4) {
                throw new BuildException(where + "not group:artifact:version[:classifier]: " + text);
            }
            return new MavenCoordinates(p[0], p[1], p[2], p.length == 4 ? p[3] : null, extension);
        } catch (final io.github.potjerodekool.nabu.build.resolve.ResolveException e) {
            throw new BuildException(where + e.getMessage(), e);
        }
    }

    void write(final Path file) {
        final Path temp = file.resolveSibling(file.getFileName() + ".part");
        try {
            Files.writeString(temp, format(), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new BuildException("cannot write " + file + ": " + e.getMessage(), e);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (final IOException e) {
                // a leftover temporary file
            }
        }
    }
}
