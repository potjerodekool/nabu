package io.github.potjerodekool.nabu.security.sbom;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.io.ParsingMode;
import com.electronwill.nightconfig.toml.TomlFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * VEX: what the maintainer states about whether a vulnerability affects the product, read from {@code nabu.vex.toml} and written as CycloneDX 1.5.
 *
 * <pre>
 * [[statement]]
 * vulnerability = "CVE-2026-1234"
 * component = "pkg:maven/org.example/lib@1.0"
 * status = "not_affected"          # not_affected, affected, fixed or under_investigation
 * justification = "code_not_reachable"
 * detail = "the parser is never called"
 * owner = "name"
 * date = 2026-12-28
 * </pre>
 *
 * <b>Only statements are exported.</b> An accepted exception of the policy takes a risk for a time; it says nothing about whether the product is
 * affected, so it is not read here. A statement is about one version of a component (its package URL) and does not carry over to another.
 */
public final class Vex {

    public static final String FILE = "nabu.vex.toml";

    /** The status of a statement, and what CycloneDX calls it. */
    private static final Map<String, String> STATES = Map.of("not_affected", "not_affected", "affected", "exploitable", "fixed", "resolved",
            "under_investigation", "in_triage");

    private static final Set<String> JUSTIFICATIONS = Set.of("code_not_present", "code_not_reachable", "requires_configuration",
            "requires_dependency", "requires_environment", "protected_by_compiler", "protected_at_runtime", "protected_at_perimeter",
            "protected_by_mitigating_control");

    private static final Set<String> KEYS = Set.of("vulnerability", "component", "status", "justification", "detail", "owner", "date");

    public record Statement(String vulnerability, String component, String status, String justification, String detail, String owner, LocalDate date) {
    }

    /**
     * @param json       the CycloneDX document
     * @param statements how many statements are in it
     * @param unused     statements about a component that the SBOM does not have
     */
    public record Document(String json, int statements, List<Statement> unused) {
    }

    private Vex() {
    }

    public static List<Statement> read(final Path file) {
        final Config root = Config.of(LinkedHashMap::new, TomlFormat.instance());
        try {
            new TomlParser().parse(Files.readString(file, StandardCharsets.UTF_8), root, ParsingMode.REPLACE);
        } catch (final IOException e) {
            throw new SbomException("cannot read " + file + ": " + e.getMessage());
        } catch (final RuntimeException e) {
            throw new SbomException(file + " is not valid TOML: " + e.getMessage());
        }
        if (!(root.valueMap().get("statement") instanceof List<?> list) || root.valueMap().size() != 1) {
            throw new SbomException(file + ": expected only [[statement]] tables");
        }
        final var result = new ArrayList<Statement>();
        final var seen = new java.util.HashSet<String>();
        int number = 0;
        for (final var entry : list) {
            final var where = file.getFileName() + ", statement " + (++number) + ": ";
            if (!(entry instanceof Config table)) {
                throw new SbomException(where + "is not a table");
            }
            final var values = table.valueMap();
            for (final var key : values.keySet()) {
                if (!KEYS.contains(key)) {
                    throw new SbomException(where + "unknown key " + key);
                }
            }
            final var status = required(values, "status", where);
            if (!STATES.containsKey(status)) {
                throw new SbomException(where + "status is not_affected, affected, fixed or under_investigation, not " + status);
            }
            final var justification = values.get("justification") instanceof String s ? s : null;
            if (status.equals("not_affected") && justification == null) {
                throw new SbomException(where + "not_affected needs a justification: " + new java.util.TreeSet<>(JUSTIFICATIONS));
            }
            if (justification != null && (!status.equals("not_affected") || !JUSTIFICATIONS.contains(justification))) {
                throw new SbomException(where + "justification goes with not_affected only, and is one of " + new java.util.TreeSet<>(JUSTIFICATIONS));
            }
            if (!(values.get("date") instanceof Temporal date)) {
                throw new SbomException(where + "date is needed (date = 2026-12-28)");
            }
            final var statement = new Statement(required(values, "vulnerability", where), required(values, "component", where), status,
                    justification, values.get("detail") instanceof String s ? s : null, required(values, "owner", where), LocalDate.from(date));
            if (!seen.add(statement.vulnerability() + " " + statement.component())) {
                throw new SbomException(where + "there is a statement about this vulnerability and component already");
            }
            result.add(statement);
        }
        return result;
    }

    private static String required(final Map<String, Object> values, final String key, final String where) {
        if (values.get(key) instanceof String s && !s.isBlank()) {
            return s;
        }
        throw new SbomException(where + key + " is needed");
    }

    /** A package URL without its qualifiers: other tools write {@code ?type=jar} and the like, which a statement does not need to repeat. */
    private static String plain(final String purl) {
        return purl.split("[?#]", 2)[0];
    }

    /** The VEX document for the components of this SBOM. */
    public static Document write(final Bom bom, final List<Statement> statements, final Instant timestamp) {
        return write(bom, statements, timestamp, Map.of());
    }

    /** @param about properties of the metadata, to say which file the document is about */
    public static Document write(final Bom bom, final List<Statement> statements, final Instant timestamp, final Map<String, String> about) {
        final var known = new LinkedHashMap<String, String>();
        bom.components().forEach(c -> known.putIfAbsent(plain(c.bomRef()), c.bomRef()));
        final var unused = new ArrayList<Statement>();
        final var vulnerabilities = new ArrayList<Object>();
        for (final var s : statements) {
            final var ref = known.get(plain(s.component()));
            if (ref == null) {
                unused.add(s);
                continue;
            }
            final var analysis = new LinkedHashMap<String, Object>();
            analysis.put("state", STATES.get(s.status()));
            if (s.justification() != null) {
                analysis.put("justification", s.justification());
            }
            if (s.detail() != null) {
                analysis.put("detail", s.detail());
            }
            final var v = new LinkedHashMap<String, Object>();
            v.put("id", s.vulnerability());
            v.put("analysis", analysis);
            v.put("affects", List.of(Map.of("ref", ref)));
            v.put("properties", List.of(property("nabu:vex.owner", s.owner()), property("nabu:vex.date", s.date().toString())));
            vulnerabilities.add(v);
        }
        final var subject = new LinkedHashMap<String, Object>();
        subject.put("type", bom.subject().type());
        subject.put("bom-ref", bom.subject().bomRef());
        subject.put("name", bom.subject().name());
        if (bom.subject().version() != null) {
            subject.put("version", bom.subject().version());
        }
        final var metadata = new LinkedHashMap<String, Object>();
        metadata.put("timestamp", timestamp.toString());
        metadata.put("component", subject);
        if (!about.isEmpty()) {
            metadata.put("properties", about.entrySet().stream().map(e -> property(e.getKey(), e.getValue())).toList());
        }

        final var affected = statements.stream().map(s -> known.get(plain(s.component()))).filter(java.util.Objects::nonNull).distinct().toList();
        final var components = new ArrayList<Object>();
        for (final var c : bom.components()) {
            if (affected.contains(c.bomRef())) {
                final var m = new LinkedHashMap<String, Object>();
                m.put("type", c.type());
                m.put("bom-ref", c.bomRef());
                m.put("name", c.name());
                if (c.purl() != null) {
                    m.put("purl", c.purl());
                }
                components.add(m);
            }
        }
        final var root = new LinkedHashMap<String, Object>();
        root.put("bomFormat", "CycloneDX");
        root.put("specVersion", CycloneDx.SPEC_VERSION);
        root.put("version", 1);
        root.put("metadata", metadata);
        root.put("components", components);
        root.put("vulnerabilities", vulnerabilities);
        return new Document(Json.write(root), vulnerabilities.size(), unused);
    }

    private static Map<String, Object> property(final String name, final String value) {
        final var p = new LinkedHashMap<String, Object>();
        p.put("name", name);
        p.put("value", value);
        return p;
    }
}
