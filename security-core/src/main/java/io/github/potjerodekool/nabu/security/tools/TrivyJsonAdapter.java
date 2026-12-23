package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.Fingerprints;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The JSON of {@code trivy ... --format json} (schema version 2): {@code {"SchemaVersion": 2, "Results": [{"Target", "Vulnerabilities": [...], "Misconfigurations": [...], "Secrets": [...],
 * "Licenses": [...]}]}}. Trivy finds several kinds of problem in one run, so the category of a finding comes from the list it is in (vulnerability, configuration, secret, license), not
 * from the entry of the tool. Trivy's severities are CRITICAL, HIGH, MEDIUM, LOW and UNKNOWN; <b>UNKNOWN counts as MEDIUM</b>, so that a finding whose severity nobody has judged is not hidden
 * under a threshold. A {@code SchemaVersion} that is not 2, or a result that is not what is described here, makes the whole output unreadable (INCOMPLETE, never a pass); an output with no
 * {@code Results} at all is read as a run that found nothing, which is what Trivy writes then. The output is untrusted: texts are cleaned and limited, paths made relative, and what a secret
 * matched ({@code Match}, {@code Code}) is never kept. This adapter was written from the documented output of Trivy and is tested against that and, with {@code TrivyTest}, against a run of Trivy 0.77.0.
 */
public final class TrivyJsonAdapter {

    private static final int MAX_TEXT = 2000;
    private static final int MAX_ORIGINAL = 4000;

    private TrivyJsonAdapter() {
    }

    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory ignored, final Path projectRoot) {
        final Map<String, Object> root;
        try {
            root = JsonReader.object(JsonReader.parse(text));
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + SarifAdapter.clean(e.getMessage(), 200) + ")");
        }
        if (root == null || !(root.get("SchemaVersion") instanceof Number version)) {
            throw new ToolException(tool + ": the output is not the JSON of trivy (it has no SchemaVersion)");
        }
        if (version.intValue() != 2) {
            throw new ToolException(tool + ": the output has SchemaVersion " + version + ", and Nabu reads 2");
        }
        final var results = root.get("Results");
        if (results == null) {
            return List.of();
        }
        if (!(results instanceof List<?> list)) {
            throw new ToolException(tool + ": Results is not a list");
        }
        final var findings = new ArrayList<SecurityFinding>();
        int resultIndex = 0;
        for (final var item : list) {
            resultIndex++;
            if (!(item instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": result " + resultIndex + " is not an object");
            }
            final var result = JsonReader.object(item);
            final var target = result.get("Target") instanceof String t && !t.isBlank() ? t : null;
            read(result, "Vulnerabilities", FindingCategory.VULNERABILITY, target, tool, projectRoot, findings);
            read(result, "Misconfigurations", FindingCategory.CONFIGURATION, target, tool, projectRoot, findings);
            read(result, "Secrets", FindingCategory.SECRET, target, tool, projectRoot, findings);
            read(result, "Licenses", FindingCategory.LICENSE, target, tool, projectRoot, findings);
        }
        return findings;
    }

    private static void read(final Map<String, Object> result, final String key, final FindingCategory category, final String target, final String tool,
                             final Path projectRoot, final List<SecurityFinding> findings) {
        final var value = result.get(key);
        if (value == null) {
            return;
        }
        if (!(value instanceof List<?> entries)) {
            throw new ToolException(tool + ": " + key + " is not a list");
        }
        for (final var entry : entries) {
            if (findings.size() >= SarifAdapter.MAX_RESULTS) {
                throw new ToolException(tool + ": more than " + SarifAdapter.MAX_RESULTS + " results; the output is not used");
            }
            if (!(entry instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": an entry of " + key + " is not an object");
            }
            findings.add(finding(JsonReader.object(entry), key, category, target, tool, projectRoot, findings.size() + 1));
        }
    }

    private static SecurityFinding finding(final Map<String, Object> e, final String key, final FindingCategory category, final String target, final String tool,
                                           final Path projectRoot, final int index) {
        final var idKey = switch (category) {
            case VULNERABILITY -> "VulnerabilityID";
            case CONFIGURATION -> "ID";
            case SECRET -> "RuleID";
            default -> "Name";
        };
        if (!(e.get(idKey) instanceof String id) || id.isBlank()) {
            throw new ToolException(tool + ": an entry of " + key + " has no " + idKey);
        }
        final var ruleId = SarifAdapter.clean(id, 200);
        final var severity = severity(e.get("Severity"), tool, ruleId);
        final var title = e.get("Title") instanceof String t && !t.isBlank() ? SarifAdapter.clean(t, 200) : ruleId;
        var message = title;
        for (final var field : List.of("Message", "Description")) {
            if (e.get(field) instanceof String d && !d.isBlank()) {
                message = SarifAdapter.clean(d, MAX_TEXT);
                break;
            }
        }
        String component = null;
        String vulnerabilityId = null;
        String remediation = null;
        final var references = new ArrayList<String>();
        if (category == FindingCategory.VULNERABILITY) {
            vulnerabilityId = ruleId;
            if (e.get("PkgIdentifier") instanceof Map<?, ?> identifier && JsonReader.object(identifier).get("PURL") instanceof String purl && !purl.isBlank()) {
                component = SarifAdapter.clean(purl, 300);
            } else if (e.get("PkgName") instanceof String name && !name.isBlank()) {
                component = SarifAdapter.clean(name + (e.get("InstalledVersion") instanceof String v && !v.isBlank() ? "@" + v : ""), 300);
            }
            if (e.get("FixedVersion") instanceof String fixed && !fixed.isBlank()) {
                remediation = "fixed in " + SarifAdapter.clean(fixed, 200);
            }
            if (e.get("PrimaryURL") instanceof String url && url.startsWith("https://")) {
                references.add(SarifAdapter.clean(url, 300));
            }
        } else if (category == FindingCategory.CONFIGURATION && e.get("Resolution") instanceof String resolution && !resolution.isBlank()) {
            remediation = SarifAdapter.clean(resolution, 500);
        } else if (category == FindingCategory.LICENSE && e.get("PkgName") instanceof String name && !name.isBlank()) {
            component = SarifAdapter.clean(name, 300);
        }
        var path = target;
        int line = 0;
        if (e.get("CauseMetadata") instanceof Map<?, ?> cause && JsonReader.object(cause).get("StartLine") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
            line = n.intValue();
        }
        if (e.get("StartLine") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
            line = n.intValue();
        }
        if (e.get("FilePath") instanceof String file && !file.isBlank()) {
            path = file;
        }
        final var location = path == null ? null : new Location(SarifAdapter.relative(path, projectRoot), line);
        final var fingerprint = Fingerprints.of(category, ruleId, tool, vulnerabilityId, component, location);
        String original = null;
        if (category != FindingCategory.SECRET) {
            final var copy = new LinkedHashMap<String, Object>(e);
            copy.remove("CauseMetadata");
            copy.remove("Match");
            copy.remove("Code");
            original = SarifAdapter.clean(Json.write(copy), MAX_ORIGINAL);
        }
        return new SecurityFinding(tool + "-" + index, ruleId, category, severity, Confidence.MEDIUM, firstLine(title), message, location, component, vulnerabilityId, tool,
                fingerprint, references, FindingStatus.OPEN, remediation, original);
    }

    private static Severity severity(final Object value, final String tool, final String ruleId) {
        if (value instanceof String s) {
            switch (s.toUpperCase(Locale.ROOT)) {
                case "CRITICAL" -> {
                    return Severity.CRITICAL;
                }
                case "HIGH" -> {
                    return Severity.HIGH;
                }
                case "MEDIUM", "UNKNOWN" -> {
                    return Severity.MEDIUM;
                }
                case "LOW" -> {
                    return Severity.LOW;
                }
                case "INFO" -> {
                    return Severity.INFO;
                }
                default -> {
                }
            }
        }
        throw new ToolException(tool + ": " + ruleId + " has the severity " + SarifAdapter.clean(String.valueOf(value), 40) + ", which Nabu does not know (CRITICAL, HIGH, MEDIUM, LOW, UNKNOWN)");
    }

    private static String firstLine(final String text) {
        final var i = text.indexOf('\n');
        final var line = i < 0 ? text : text.substring(0, i);
        return line.length() > 200 ? line.substring(0, 200) : line;
    }
}
