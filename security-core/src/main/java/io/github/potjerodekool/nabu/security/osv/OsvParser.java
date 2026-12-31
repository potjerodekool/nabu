package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Reads a record of OSV (<a href="https://ossf.github.io/osv-schema/">schema</a>) and keeps what concerns the {@code Maven} ecosystem. A
 * record without a Maven package gives null. The severity is the CVSS v3 base score of the record when it has a vector that can be
 * scored; otherwise the {@code severity} that GitHub puts in {@code database_specific}; otherwise none.
 */
public final class OsvParser {

    private OsvParser() {
    }

    /** @return the advisory, or null if no package of it is a Maven package; @throws IllegalArgumentException if the text is not an OSV record */
    public static Advisory parse(final String source, final String json) {
        return parse(source, Ecosystem.MAVEN, json);
    }

    /** As {@link #parse(String, String)}, for the packages of another ecosystem. */
    public static Advisory parse(final String source, final Ecosystem ecosystem, final String json) {
        final Map<String, Object> root;
        try {
            if (!(JsonReader.parse(json) instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("an OSV record is a JSON object");
            }
            root = JsonReader.object(JsonReader.parse(json));
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException("not an OSV record: " + e.getMessage());
        }
        final var id = string(root.get("id"));
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("not an OSV record: no id");
        }
        final var affected = new ArrayList<Advisory.Affected>();
        for (final var a : list(root.get("affected"))) {
            final var map = map(a);
            final var pkg = map(map.get("package"));
            if (!ecosystem.id().equals(string(pkg.get("ecosystem"))) || string(pkg.get("name")) == null) {
                continue;
            }
            final var versions = new ArrayList<String>();
            for (final var v : list(map.get("versions"))) {
                if (v instanceof String s) {
                    versions.add(s);
                }
            }
            final var ranges = new ArrayList<Advisory.Range>();
            for (final var r : list(map.get("ranges"))) {
                final var range = map(r);
                final var type = string(range.get("type"));
                if (!"ECOSYSTEM".equals(type) && !"SEMVER".equals(type)) {
                    continue;
                }
                final var events = new ArrayList<Advisory.Event>();
                for (final var e : list(range.get("events"))) {
                    final var event = map(e);
                    for (final var kind : List.of("introduced", "fixed", "last_affected", "limit")) {
                        if (event.get(kind) instanceof String version) {
                            events.add(new Advisory.Event(kind, version));
                        }
                    }
                }
                ranges.add(new Advisory.Range(type, events));
            }
            affected.add(new Advisory.Affected(ecosystem.normalize(string(pkg.get("name"))), versions, ranges));
        }
        if (affected.isEmpty()) {
            return null;
        }
        final var aliases = new ArrayList<String>();
        for (final var a : list(root.get("aliases"))) {
            if (a instanceof String s) {
                aliases.add(s);
            }
        }
        final var references = new ArrayList<String>();
        for (final var r : list(root.get("references"))) {
            final var url = string(map(r).get("url"));
            if (url != null) {
                references.add(url);
            }
        }
        Severity severity = null;
        String basis = null;
        for (final var s : list(root.get("severity"))) {
            final var map = map(s);
            final var score = Cvss.baseScore(string(map.get("score")));
            if (score >= 0 && (severity == null || Cvss.severity(score).atLeast(severity))) {
                severity = Cvss.severity(score);
                basis = "CVSS_V3 " + score;
            }
        }
        if (severity == null) {
            final var text = string(map(root.get("database_specific")).get("severity"));
            severity = fromText(text);
            basis = severity == null ? null : "database_specific " + text;
        }
        // a record of the OpenSSF about a package that is malicious has no severity, and is as bad as it gets
        if (severity == null && id.startsWith("MAL-")) {
            severity = Severity.CRITICAL;
            basis = "malicious package";
        }
        return new Advisory(source, id, aliases, orEmpty(string(root.get("summary"))), orEmpty(string(root.get("details"))), severity, basis,
                orEmpty(string(root.get("modified"))), affected, references, sha256(json));
    }

    private static Severity fromText(final String text) {
        if (text == null) {
            return null;
        }
        return switch (text.toUpperCase(java.util.Locale.ROOT)) {
            case "CRITICAL" -> Severity.CRITICAL;
            case "HIGH" -> Severity.HIGH;
            case "MODERATE", "MEDIUM" -> Severity.MEDIUM;
            case "LOW" -> Severity.LOW;
            default -> null;
        };
    }

    private static String orEmpty(final String s) {
        return s == null ? "" : s;
    }

    private static String string(final Object o) {
        return o instanceof String s ? s : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(final Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(final Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }

    static String sha256(final String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
