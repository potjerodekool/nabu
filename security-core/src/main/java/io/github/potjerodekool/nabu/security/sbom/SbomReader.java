package io.github.potjerodekool.nabu.security.sbom;

import io.github.potjerodekool.nabu.security.osv.JsonReader;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads a stored CycloneDX JSON SBOM, of Nabu or of another tool, as far as matching it against the vulnerability data needs: what it
 * describes, its components with their Maven coordinates, and which tool made it. A component that cannot be matched is marked incomplete,
 * so that a check of it is never called complete.
 */
public final class SbomReader {

    private static final long MAX_SIZE = 64L * 1024 * 1024;
    private static final int MAX_DEPTH = 32;

    private SbomReader() {
    }

    /** @return the SBOM; its {@code toolName} and {@code toolVersion} are those of the tool that made it, or "unknown" */
    public static Bom read(final Path file) {
        try {
            if (Files.size(file) > MAX_SIZE) {
                throw new SbomException(file + " is larger than " + MAX_SIZE + " bytes: not read");
            }
            final var root = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            if (!"CycloneDX".equals(root.get("bomFormat"))) {
                throw new SbomException(file + " is not a CycloneDX SBOM in JSON (bomFormat is not CycloneDX)");
            }
            final var components = new ArrayList<Component>();
            collect(root.get("components"), components, 0);

            var toolName = "unknown";
            var toolVersion = "unknown";
            var timestamp = Instant.EPOCH;
            var subjectName = file.getFileName().toString();
            String subjectVersion = null;
            if (root.get("metadata") instanceof Map<?, ?> metadata) {
                final var tool = firstTool(metadata.get("tools"));
                if (tool != null) {
                    toolName = text(tool, "name", toolName);
                    toolVersion = text(tool, "version", toolVersion);
                }
                if (metadata.get("component") instanceof Map<?, ?> subject) {
                    subjectName = text(subject, "name", subjectName);
                    subjectVersion = text(subject, "version", null);
                }
                if (metadata.get("timestamp") instanceof String s) {
                    timestamp = Instant.parse(s);
                }
            }
            final var subject = new Component("application", "sbom:subject", null, subjectName, subjectVersion, null, null, null, null, null,
                    Map.of());
            return new Bom(subject, components, List.of(), toolName, toolVersion, timestamp, Map.of());
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        } catch (final SbomException e) {
            throw e;
        } catch (final RuntimeException e) {
            throw new SbomException(file + " cannot be read as a CycloneDX SBOM: " + e.getMessage());
        }
    }

    /** {@code metadata.tools} is a list of tools (CycloneDX 1.4) or an object with components (1.5). */
    private static Map<?, ?> firstTool(final Object tools) {
        final var list = tools instanceof Map<?, ?> m ? m.get("components") : tools;
        return list instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> first ? first : null;
    }

    private static void collect(final Object list, final List<Component> out, final int depth) {
        if (list == null) {
            return;
        }
        if (depth > MAX_DEPTH) {
            throw new SbomException("the components of the SBOM are nested more than " + MAX_DEPTH + " deep");
        }
        for (final var entry : JsonReader.array(list)) {
            final var c = JsonReader.object(entry);
            collect(c.get("components"), out, depth + 1);
            final var type = text(c, "type", "library");
            if (type.equals("file")) {
                continue; // the files that a scanner saw, not something with a version
            }
            out.add(component(c, type));
        }
    }

    private static Component component(final Map<String, Object> c, final String type) {
        var name = text(c, "name", "(no name)");
        var group = text(c, "group", null);
        var version = text(c, "version", null);
        final var purl = text(c, "purl", null);
        final var properties = new LinkedHashMap<String, String>();
        var workspace = false;
        if (c.get("properties") instanceof List<?> list) {
            for (final var p : list) {
                if (p instanceof Map<?, ?> m && ("nabu:scope".equals(m.get("name")) || "nabu:linked-into".equals(m.get("name")))) {
                    properties.put((String) m.get("name"), String.valueOf(m.get("value")));
                }
                workspace |= p instanceof Map<?, ?> m && "nabu:origin".equals(m.get("name")) && "workspace".equals(m.get("value"));
            }
        }
        var matchable = false;
        if (purl != null && purl.startsWith("pkg:maven/")) {
            // the coordinates of the package URL are what is matched; group and name of a scanner are not always those of Maven
            var coordinates = purl.substring("pkg:maven/".length());
            final int end = coordinates.indexOf('?') >= 0 ? coordinates.indexOf('?') : coordinates.indexOf('#');
            coordinates = end >= 0 ? coordinates.substring(0, end) : coordinates;
            final int at = coordinates.lastIndexOf('@');
            final int slash = coordinates.indexOf('/');
            if (at > 0 && slash > 0 && slash < at) {
                group = URLDecoder.decode(coordinates.substring(0, slash), StandardCharsets.UTF_8);
                name = URLDecoder.decode(coordinates.substring(slash + 1, at), StandardCharsets.UTF_8);
                version = URLDecoder.decode(coordinates.substring(at + 1).replace("+", "%2B"), StandardCharsets.UTF_8);
                matchable = true;
            }
        }
        // npm, Cargo, Python and Go, as other tools write them: pkg:npm/%40scope/name@1.0.0
        final var other = io.github.potjerodekool.nabu.security.osv.Ecosystem.ofPurl(purl);
        if (!matchable && other != null && other != io.github.potjerodekool.nabu.security.osv.Ecosystem.MAVEN) {
            var coordinates = purl.substring(purl.indexOf('/') + 1).split("[?#]", 2)[0];
            final int at = coordinates.lastIndexOf('@');
            if (at > 0) {
                group = null;
                name = URLDecoder.decode(coordinates.substring(0, at).replace("+", "%2B"), StandardCharsets.UTF_8);
                version = URLDecoder.decode(coordinates.substring(at + 1).replace("+", "%2B"), StandardCharsets.UTF_8);
                matchable = true;
            }
        }
        final String incomplete = matchable || workspace ? null : "not a package with a version of Maven, npm, crates.io, PyPI or Go";
        return new Component(type, purl != null ? purl : text(c, "bom-ref", name), group, name, version, matchable ? purl : null, null, null,
                null, incomplete, properties);
    }

    private static String text(final Map<?, ?> map, final String key, final String otherwise) {
        return map.get(key) instanceof String s && !s.isBlank() ? s : otherwise;
    }
}
