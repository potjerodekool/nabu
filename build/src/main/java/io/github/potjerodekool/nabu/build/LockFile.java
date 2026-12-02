package io.github.potjerodekool.nabu.build;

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
 * artifact org.example:lib:1.0:sources@jar runtime 91af...
 * </pre>
 *
 * {@code declared} is the hash of what the module asks for (its dependencies and repositories): when module.toml changes it, the lock is
 * out of date.
 */
final class LockFile {

    record Artifact(MavenCoordinates coordinates, String scope, String sha256) {

        String format() {
            final var c = coordinates;
            return "artifact " + c.groupId() + ":" + c.artifactId() + ":" + c.version() + (c.classifier() != null ? ":" + c.classifier() : "")
                    + (c.extension().equals("jar") ? "" : "@" + c.extension()) + " " + scope + " " + sha256;
        }
    }

    record ModuleLock(String name, String declared, List<Artifact> artifacts) {
    }

    static final String NAME = "nabu.lock";
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");

    private final List<ModuleLock> modules;

    LockFile(final List<ModuleLock> modules) {
        this.modules = List.copyOf(modules);
    }

    static LockFile empty() {
        return new LockFile(List.of());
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
        return new LockFile(result);
    }

    String format() {
        final StringBuilder sb = new StringBuilder("# nabu.lock: written by nabu build. Commit it.\nformat 1\n");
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
                    if (p.length != 2 || !p[1].equals("1")) {
                        throw new BuildException(where + "unknown format (this nabu reads format 1): " + line);
                    }
                    format = true;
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
                default -> throw new BuildException(where + "not understood: " + line);
            }
        }
        finish(result, name, declared, artifacts, file.getFileName() + ": ");
        if (!format) {
            throw new BuildException(file.getFileName() + ": the line \"format 1\" is missing");
        }
        return new LockFile(result);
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
