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
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The format for a tool or a wrapper that is made for Nabu, without the weight of SARIF:
 * <pre>{"format": "nabu-findings/1", "findings": [{"ruleId": "...", "severity": "HIGH", "message": "...", "title": "...", "path": "src/A.java", "line": 12,
 *  "confidence": "MEDIUM"}]}</pre>
 * {@code ruleId}, {@code severity} (CRITICAL, HIGH, MEDIUM, LOW or INFO: <b>there is no default, a severity that is missing or not one of these is an error</b>,
 * so that a tool cannot hide a finding by a guess) and {@code message} are required. A finding is not read from anything else than these fields. The output is untrusted,
 * as that of SARIF is: texts are cleaned and shortened, a path is made relative to the project, the number of findings is limited, and for secrets no original is kept.
 */
public final class NabuFindingsAdapter {

    public static final String FORMAT = "nabu-findings/1";
    private static final int MAX_TEXT = 2000;
    private static final int MAX_ORIGINAL = 4000;

    private NabuFindingsAdapter() {
    }

    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory category, final Path projectRoot) {
        final Map<String, Object> root;
        try {
            root = JsonReader.object(JsonReader.parse(text));
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + SarifAdapter.clean(e.getMessage(), 200) + ")");
        }
        if (root == null || !FORMAT.equals(root.get("format"))) {
            throw new ToolException(tool + ": the output is not " + FORMAT);
        }
        if (!(root.get("findings") instanceof List<?> list)) {
            throw new ToolException(tool + ": the output has no list of findings");
        }
        if (list.size() > SarifAdapter.MAX_RESULTS) {
            throw new ToolException(tool + ": more than " + SarifAdapter.MAX_RESULTS + " findings; the output is not used");
        }
        final var findings = new ArrayList<SecurityFinding>();
        int index = 0;
        for (final var item : list) {
            index++;
            if (!(item instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": finding " + index + " is not an object");
            }
            final var f = JsonReader.object(item);
            final var ruleId = required(f, "ruleId", tool, index);
            final var message = required(f, "message", tool, index);
            final var severity = severity(required(f, "severity", tool, index), tool, index);
            final var title = f.get("title") instanceof String t && !t.isBlank() ? SarifAdapter.clean(t, 200) : firstLine(message);
            final var confidence = confidence(f.get("confidence"), tool, index);
            Location location = null;
            if (f.get("path") instanceof String path && !path.isBlank()) {
                int line = 0;
                if (f.get("line") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
                    line = n.intValue();
                }
                location = new Location(SarifAdapter.relative(path, projectRoot), line);
            }
            final var fingerprint = Fingerprints.of(category, ruleId, tool, null, category == FindingCategory.VULNERABILITY ? message : null, location);
            final String original = category == FindingCategory.SECRET ? null : SarifAdapter.clean(Json.write(f), MAX_ORIGINAL);
            findings.add(new SecurityFinding(tool + "-" + index, ruleId, category, severity, confidence, title, message, location, null, null, tool, fingerprint,
                    List.of(), FindingStatus.OPEN, null, original));
        }
        return findings;
    }

    private static String required(final Map<String, Object> finding, final String key, final String tool, final int index) {
        if (!(finding.get(key) instanceof String s) || s.isBlank()) {
            throw new ToolException(tool + ": finding " + index + " has no " + key);
        }
        return SarifAdapter.clean(s, key.equals("message") ? MAX_TEXT : 200);
    }

    private static Severity severity(final String text, final String tool, final int index) {
        try {
            return Severity.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new ToolException(tool + ": finding " + index + " has the severity " + text + ", which is not one of CRITICAL, HIGH, MEDIUM, LOW, INFO");
        }
    }

    private static Confidence confidence(final Object value, final String tool, final int index) {
        if (value == null) {
            return Confidence.MEDIUM;
        }
        try {
            return Confidence.valueOf(String.valueOf(value).toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new ToolException(tool + ": finding " + index + " has the confidence " + SarifAdapter.clean(String.valueOf(value), 40) + ", which is not HIGH, MEDIUM or LOW");
        }
    }

    private static String firstLine(final String text) {
        final var i = text.indexOf('\n');
        final var line = i < 0 ? text : text.substring(0, i);
        return line.length() > 200 ? line.substring(0, 200) : line;
    }
}
