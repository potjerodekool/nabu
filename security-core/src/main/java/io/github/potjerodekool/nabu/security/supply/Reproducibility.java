package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * The result of {@code nabu reproduce} for a module ({@code nabu-reproducibility/1}), kept in {@code target/nabu/security/<module>.reproducibility.json}
 * so that the provenance and the release gate can use it. <b>It counts only for the jar it was made for:</b> the file holds the SHA-256 of
 * that jar, and a result for another jar (the source changed since) is "not checked", never "reproducible".
 */
public final class Reproducibility {

    public static final String FORMAT = "nabu-reproducibility/1";

    /** What is known about a jar. */
    public enum Status { REPRODUCIBLE, NOT_REPRODUCIBLE, NOT_CHECKED, STALE }

    public record Result(Status status, String message) {
    }

    private Reproducibility() {
    }

    public static Path file(final Path projectDirectory, final String module) {
        return projectDirectory.resolve("target/nabu/security").resolve(module + ".reproducibility.json");
    }

    /** The result for the native executable ({@code nabu reproduce --native}); a file of its own, the jar and the executable are checked apart. */
    public static Path nativeFile(final Path projectDirectory, final String module) {
        return projectDirectory.resolve("target/nabu/security").resolve(module + ".native-reproducibility.json");
    }

    /** What is checked: its file, the key of its hash and the words in the messages. */
    private record Kind(Path file, String hashKey, String noun, String command, String builds) {
    }

    private static Kind jarKind(final Path projectDirectory, final String module) {
        return new Kind(file(projectDirectory, module), "jarSha256", "jar", "nabu reproduce", "two clean builds");
    }

    private static Kind nativeKind(final Path projectDirectory, final String module) {
        return new Kind(nativeFile(projectDirectory, module), "executableSha256", "executable", "nabu reproduce --native", "two native builds");
    }

    public static void write(final Path projectDirectory, final String module, final Path jar, final boolean reproducible, final List<String> differences,
                             final String environment, final Instant now) {
        write(jarKind(projectDirectory, module), module, jar, reproducible, differences, environment, now);
    }

    public static void writeNative(final Path projectDirectory, final String module, final Path executable, final boolean reproducible, final List<String> differences,
                                   final String environment, final Instant now) {
        write(nativeKind(projectDirectory, module), module, executable, reproducible, differences, environment, now);
    }

    private static void write(final Kind kind, final String module, final Path artifact, final boolean reproducible, final List<String> differences,
                              final String environment, final Instant now) {
        try {
            final var root = new LinkedHashMap<String, Object>();
            root.put("format", FORMAT);
            root.put("module", module);
            root.put("checkedAt", now.toString());
            root.put(kind.hashKey(), Signatures.sha256(artifact));
            root.put("reproducible", reproducible);
            root.put("environment", environment);
            root.put("differences", differences);
            Files.createDirectories(kind.file().getParent());
            Files.writeString(kind.file(), Json.write(root), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new SupplyException("cannot write the result of the reproducibility check: " + e.getMessage());
        }
    }

    /** What the result of the check says about this jar. */
    public static Result of(final Path projectDirectory, final String module, final Path jar) {
        return of(jarKind(projectDirectory, module), module, jar);
    }

    /** What the result of the check says about this native executable. */
    public static Result ofNative(final Path projectDirectory, final String module, final Path executable) {
        return of(nativeKind(projectDirectory, module), module, executable);
    }

    private static Result of(final Kind kind, final String module, final Path artifact) {
        final var file = kind.file();
        if (!Files.exists(file)) {
            return new Result(Status.NOT_CHECKED, "not checked: " + kind.command() + " has not been run for " + module);
        }
        try {
            final var map = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            if (!FORMAT.equals(map.get("format"))) {
                return new Result(Status.NOT_CHECKED, "not checked: " + file.getFileName() + " is not " + FORMAT);
            }
            if (!Files.exists(artifact) || !Signatures.sha256(artifact).equals(map.get(kind.hashKey()))) {
                return new Result(Status.STALE, "not checked for this " + kind.noun() + ": the result of " + kind.command() + " is for another " + kind.noun() + " (run it again)");
            }
            final var when = map.get("checkedAt");
            if (Boolean.TRUE.equals(map.get("reproducible"))) {
                return new Result(Status.REPRODUCIBLE, "reproducible: " + kind.builds() + " gave the same bytes (checked " + when + ", " + map.get("environment") + ")");
            }
            return new Result(Status.NOT_REPRODUCIBLE, "NOT reproducible (checked " + when + "): " + JsonReader.array(map.get("differences")));
        } catch (final IOException | RuntimeException e) {
            return new Result(Status.NOT_CHECKED, "not checked: " + file.getFileName() + " cannot be read (" + e.getMessage() + ")");
        }
    }
}
