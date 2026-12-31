package io.github.potjerodekool.nabu.security.sbom;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.nabu.security.osv.JsonReader;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the lock file of another build tool as the components of an SBOM, so that it can be matched without running that tool:
 * {@code package-lock.json} (and {@code npm-shrinkwrap.json}) of npm and {@code Cargo.lock} of Cargo. The own packages of the project are left
 * out. What does not come from the public registry (git, a file, another registry) cannot be matched and is marked incomplete, so that a check of
 * it is never called complete.
 */
public final class LockFileReader {

    private static final long MAX_SIZE = 64L * 1024 * 1024;

    private LockFileReader() {
    }

    public static Bom read(final Path file) {
        final var name = file.getFileName().toString();
        try {
            if (Files.size(file) > MAX_SIZE) {
                throw new SbomException(file + " is larger than " + MAX_SIZE + " bytes: not read");
            }
            final var components = new LinkedHashMap<String, Component>();
            if (name.equals("package-lock.json") || name.equals("npm-shrinkwrap.json")) {
                npm(Files.readString(file, StandardCharsets.UTF_8), components);
            } else if (name.equals("Cargo.lock")) {
                cargo(Files.readString(file, StandardCharsets.UTF_8), components);
            } else {
                throw new SbomException(name + " is not a lock file that Nabu reads: package-lock.json, npm-shrinkwrap.json or Cargo.lock");
            }
            final var subject = new Component("application", "lock:subject", null, name, null, null, null, null, null, null, Map.of());
            return new Bom(subject, List.copyOf(components.values()), List.of(), "lock file", "unknown", Instant.EPOCH, Map.of());
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        } catch (final SbomException e) {
            throw e;
        } catch (final RuntimeException e) {
            throw new SbomException(file + " cannot be read as " + name + ": " + e.getMessage());
        }
    }

    /** Version 2 and 3 have {@code packages} by their place in node_modules; version 1 has {@code dependencies}, nested. */
    private static void npm(final String text, final Map<String, Component> out) {
        final var root = JsonReader.object(JsonReader.parse(text));
        if (root.get("packages") instanceof Map<?, ?> packages) {
            packages.forEach((key, value) -> {
                final var path = (String) key;
                final var entry = JsonReader.object(value);
                final int at = path.lastIndexOf("node_modules/");
                if (at < 0 || Boolean.TRUE.equals(entry.get("link"))) {
                    return; // the project itself and its workspaces
                }
                // "name" is there for an alias: what is installed under another name
                final var name = entry.get("name") instanceof String s ? s : path.substring(at + "node_modules/".length());
                npmPackage(name, entry.get("version"), entry.get("resolved"), Boolean.TRUE.equals(entry.get("dev")), out);
            });
        } else if (root.get("dependencies") instanceof Map<?, ?> dependencies) {
            version1(dependencies, out, 0);
        } else if (!root.containsKey("lockfileVersion")) {
            throw new SbomException("this is not a package-lock.json: there is no lockfileVersion");
        }
    }

    private static void version1(final Map<?, ?> dependencies, final Map<String, Component> out, final int depth) {
        if (depth > 64) {
            throw new SbomException("the dependencies of the lock file are nested more than 64 deep");
        }
        dependencies.forEach((key, value) -> {
            final var entry = JsonReader.object(value);
            npmPackage((String) key, entry.get("version"), entry.get("resolved"), Boolean.TRUE.equals(entry.get("dev")), out);
            if (entry.get("dependencies") instanceof Map<?, ?> nested) {
                version1(nested, out, depth + 1);
            }
        });
    }

    private static void npmPackage(final String name, final Object version, final Object resolved, final boolean dev, final Map<String, Component> out) {
        final var v = version instanceof String s && s.matches("\\d+\\.\\d+\\.\\d+.*") ? s : null;
        final var from = resolved instanceof String s ? s : "";
        // a tarball of a registry (also of a mirror) is https; git and files are not the package of the registry
        final boolean registry = v != null && (from.isEmpty() || from.startsWith("http"));
        add("npm", name, v, registry, registry ? null : "not a package of a registry with a version (git, a file or a link)", dev, out);
    }

    private static void cargo(final String text, final Map<String, Component> out) {
        final Config root = new TomlParser().parse(text);
        if (!(root.get("package") instanceof List<?> packages)) {
            throw new SbomException("this is not a Cargo.lock: there is no [[package]]");
        }
        for (final var item : packages) {
            final var entry = (Config) item;
            final String name = entry.get("name");
            final String version = entry.get("version");
            final String source = entry.get("source");
            if (source == null) {
                continue; // a package of the workspace, or one by its path
            }
            final boolean registry = source.equals("registry+https://github.com/rust-lang/crates.io-index") || source.equals("sparse+https://index.crates.io/");
            add("cargo", name, version, registry, registry ? null : "not from crates.io: " + source, false, out);
        }
    }

    private static void add(final String type, final String name, final String version, final boolean matchable, final String incomplete,
                            final boolean dev, final Map<String, Component> out) {
        final var encoded = name.startsWith("@") ? "%40" + name.substring(1) : name;
        final var purl = "pkg:" + type + "/" + encoded + (version == null ? "" : "@" + URLEncoder.encode(version, StandardCharsets.UTF_8));
        final var component = new Component("library", purl, null, name, version, matchable ? purl : null, null, null, null, incomplete,
                dev ? Map.of("nabu:scope", "test") : Map.of());
        // the same package in two places of the tree is one component; used at run time wins over used to develop only
        out.merge(purl + (matchable ? "" : " " + incomplete), component, (a, b) -> a.properties().isEmpty() ? a : b);
    }
}
