package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;
import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.SbomException;
import io.github.potjerodekool.tools.Parser;
import io.github.potjerodekool.tools.ProjectException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The build attestation of a module ({@code nabu-provenance/1}, in the spirit of SLSA provenance): what was built (the jar and its
 * SHA-256), from which source (the Git revision, and whether the working tree had changes), by what (Nabu, the JDK, the system), from
 * which dependencies (the lock, with the hash of every artifact) and when, and what {@code nabu reproduce} found for this very jar. What cannot be found is written as {@code "unknown"}; nothing
 * is made up. Provenance that is not signed says what the files said, not who says so: it is signed with {@code nabu security sign}.
 */
public final class Provenance {

    public static final String FORMAT = "nabu-provenance/1";

    private Provenance() {
    }

    public static Path file(final Path projectDirectory, final String module) {
        return projectDirectory.resolve("target/nabu/security").resolve(module + ".provenance.json");
    }

    /** @param moduleName the module, or null for the first one of the project */
    public static Path write(final Path projectDirectory, final String moduleName, final String toolVersion, final Instant now,
                             final Map<String, String> environment) {
        final var project = projectDirectory.toAbsolutePath().normalize();
        final io.github.potjerodekool.tools.model.Module module;
        try {
            module = Parser.parseProject(project.resolve("project.toml")).modules().stream()
                    .filter(m -> moduleName == null || m.name().equals(moduleName)).findFirst()
                    .orElseThrow(() -> new SupplyException("no module " + moduleName + " in " + project.resolve("project.toml")));
        } catch (final ProjectException e) {
            throw new SupplyException(e.getMessage());
        }
        final var root = new LinkedHashMap<String, Object>();
        root.put("format", FORMAT);
        root.put("generatedAt", now.toString());

        final var subject = new LinkedHashMap<String, Object>();
        subject.put("module", module.name());
        subject.put("version", module.version());
        final var artifacts = new ArrayList<Object>();
        final var jar = module.directory().resolve("target/nabu").resolve(module.name() + "-" + module.version() + ".jar");
        try {
            if (Files.exists(jar)) {
                final var a = new LinkedHashMap<String, Object>();
                a.put("path", project.relativize(jar.toAbsolutePath().normalize()).toString().replace('\\', '/'));
                a.put("sha256", Signatures.sha256(jar));
                artifacts.add(a);
            }
        } catch (final IOException e) {
            throw new SupplyException("cannot read " + jar + ": " + e.getMessage());
        }
        subject.put("artifacts", artifacts);
        if (artifacts.isEmpty()) {
            subject.put("note", "the jar has not been built: this provenance has no result to attest");
        }
        root.put("subject", subject);

        final var source = new LinkedHashMap<String, Object>();
        final var revision = git(project, "rev-parse", "HEAD");
        source.put("vcs", revision == null ? "unknown" : "git");
        source.put("revision", revision == null ? "unknown" : revision);
        final var status = revision == null ? null : git(project, "status", "--porcelain");
        source.put("dirty", status == null ? "unknown" : Boolean.toString(!status.isBlank()));
        root.put("source", source);

        final var builder = new LinkedHashMap<String, Object>();
        builder.put("tool", "nabu");
        builder.put("version", toolVersion);
        builder.put("java", System.getProperty("java.version", "unknown") + " (" + System.getProperty("java.vendor", "unknown") + ")");
        builder.put("os", System.getProperty("os.name", "unknown") + " " + System.getProperty("os.version", "") + " " + System.getProperty("os.arch", ""));
        root.put("builder", builder);

        final var parameters = new LinkedHashMap<String, Object>();
        parameters.put("SOURCE_DATE_EPOCH", environment.getOrDefault("SOURCE_DATE_EPOCH", "not set"));
        root.put("parameters", parameters);

        final var materials = new LinkedHashMap<String, Object>();
        final var lockFile = project.resolve("nabu.lock");
        try {
            if (!Files.exists(lockFile)) {
                throw new SupplyException(lockFile + " does not exist: run nabu build first");
            }
            materials.put("lock", "nabu.lock sha256 " + Signatures.sha256(lockFile));
            final var dependencies = new ArrayList<Object>();
            for (final var locked : LockReader.read(lockFile)) {
                if (!locked.name().equals(module.name()) && !locked.name().startsWith(module.name() + ":")) {
                    continue;
                }
                for (final var artifact : locked.artifacts()) {
                    final var d = new LinkedHashMap<String, Object>();
                    d.put("purl", artifact.purl());
                    d.put("scope", artifact.scope());
                    d.put("sha256", artifact.sha256());
                    if (!locked.name().equals(module.name())) {
                        d.put("group", locked.name().substring(module.name().length() + 1));
                    }
                    dependencies.add(d);
                }
            }
            materials.put("dependencies", dependencies);
        } catch (final IOException | SbomException e) {
            throw new SupplyException(e.getMessage());
        }
        root.put("materials", materials);
        root.put("reproducible", Reproducibility.of(project, module.name(), jar).message());
        final var executable = nativeExecutable(module.directory(), module.name());
        if (executable != null) {
            final var nativeExecutable = new LinkedHashMap<String, Object>();
            nativeExecutable.put("path", project.relativize(executable.toAbsolutePath().normalize()).toString().replace('\\', '/'));
            try {
                nativeExecutable.put("sha256", Signatures.sha256(executable));
            } catch (final IOException e) {
                throw new SupplyException("cannot read " + executable + ": " + e.getMessage());
            }
            nativeExecutable.put("reproducible", Reproducibility.ofNative(project, module.name(), executable).message());
            nativeExecutable.put("build", nativeBuild(executable, module.name(), (String) nativeExecutable.get("sha256")));
            root.put("nativeExecutable", nativeExecutable);
        }

        try {
            final var target = file(project, module.name());
            Files.createDirectories(target.getParent());
            Files.writeString(target, Json.write(root), StandardCharsets.UTF_8);
            return target;
        } catch (final IOException e) {
            throw new SupplyException("cannot write the provenance: " + e.getMessage());
        }
    }

    /**
     * What the native backend recorded it built this executable with ({@code <module>.build.json}), or why that is unknown: there is no record, or it is of another
     * file. The record says what that build said of itself; it is not checked here.
     */
    private static Object nativeBuild(final Path executable, final String module, final String sha256) {
        final var file = executable.resolveSibling(module + ".build.json");
        if (!Files.isRegularFile(file)) {
            return "unknown: there is no " + file.getFileName() + " (build the executable with nabu native)";
        }
        try {
            final var record = new LinkedHashMap<>(JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8))));
            if (!"nabu-native-build/1".equals(record.remove("format")) || !sha256.equals(record.remove("executableSha256"))) {
                return "unknown: " + file.getFileName() + " is not about this executable";
            }
            return record;
        } catch (final IOException | RuntimeException e) {
            return "unknown: " + file.getFileName() + " cannot be read (" + e.getMessage() + ")";
        }
    }

    /** The native executable of the module, if {@code nabu native} has made one. */
    public static Path nativeExecutable(final Path moduleDirectory, final String module) {
        final var directory = moduleDirectory.resolve("target/nabu/native");
        final var windows = directory.resolve(module + ".exe");
        final var other = directory.resolve(module);
        return Files.isRegularFile(windows) ? windows : Files.isRegularFile(other) ? other : null;
    }

    /** The output of {@code git <args>} in the directory, or null if git is not there or the directory is not a repository. */
    private static String git(final Path directory, final String... args) {
        final var command = new ArrayList<String>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(args));
        try {
            final var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            final var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? out : null;
        } catch (final IOException e) {
            return null;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
