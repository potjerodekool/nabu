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
 * The JSON of {@code semgrep --json}: {@code {"results": [{"check_id", "path", "start": {"line"}, "extra": {"message", "severity", "metadata": {"confidence"}}}], "errors": []}}.
 * Semgrep's own severities are ERROR (HIGH), WARNING (MEDIUM) and INFO (LOW); anything else is an error. <b>A run that reports errors (a file it could not parse, a rule that
 * timed out) did not look at everything, so it is not read as a result</b>: it is INCOMPLETE and never a pass. The output is untrusted; the matched code ({@code extra.lines}) is not
 * kept, because it can hold a secret. This adapter was written from the documented output of Semgrep and is tested against that, not against a run of Semgrep itself.
 */
public final class SemgrepJsonAdapter {

    private static final int MAX_TEXT = 2000;
    private static final int MAX_ORIGINAL = 4000;

    private SemgrepJsonAdapter() {
    }

    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory category, final Path projectRoot) {
        final Map<String, Object> root;
        try {
            root = JsonReader.object(JsonReader.parse(text));
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + SarifAdapter.clean(e.getMessage(), 200) + ")");
        }
        if (root == null || !(root.get("results") instanceof List<?> results)) {
            throw new ToolException(tool + ": the output is not the JSON of semgrep (it has no results)");
        }
        if (root.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
            final var first = errors.get(0) instanceof Map<?, ?> m && JsonReader.object(m).get("message") instanceof String s ? ": " + SarifAdapter.clean(s, 200) : "";
            throw new ToolException(tool + " reported " + errors.size() + " error" + (errors.size() == 1 ? "" : "s") + " (it did not look at everything)" + first);
        }
        if (results.size() > SarifAdapter.MAX_RESULTS) {
            throw new ToolException(tool + ": more than " + SarifAdapter.MAX_RESULTS + " results; the output is not used");
        }
        final var findings = new ArrayList<SecurityFinding>();
        int index = 0;
        for (final var item : results) {
            index++;
            if (!(item instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": result " + index + " is not an object");
            }
            final var r = JsonReader.object(item);
            if (!(r.get("check_id") instanceof String check) || check.isBlank() || !(r.get("extra") instanceof Map<?, ?> extraMap)) {
                throw new ToolException(tool + ": result " + index + " has no check_id or no extra");
            }
            final var extra = JsonReader.object(extraMap);
            final var ruleId = SarifAdapter.clean(check, 200);
            final var message = extra.get("message") instanceof String m && !m.isBlank() ? SarifAdapter.clean(m, MAX_TEXT) : ruleId;
            final var severity = severity(extra.get("severity"), tool, index);
            Confidence confidence = Confidence.MEDIUM;
            if (extra.get("metadata") instanceof Map<?, ?> meta && JsonReader.object(meta).get("confidence") instanceof String c) {
                try {
                    confidence = Confidence.valueOf(c.toUpperCase(Locale.ROOT));
                } catch (final IllegalArgumentException e) {
                    // a confidence that Semgrep gives and Nabu does not have: MEDIUM
                }
            }
            Location location = null;
            if (r.get("path") instanceof String path && !path.isBlank()) {
                int line = 0;
                if (r.get("start") instanceof Map<?, ?> start && JsonReader.object(start).get("line") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
                    line = n.intValue();
                }
                location = new Location(SarifAdapter.relative(path, projectRoot), line);
            }
            final var fingerprint = Fingerprints.of(category, ruleId, tool, null, null, location);
            String original = null;
            if (category != FindingCategory.SECRET) {
                final var copy = new LinkedHashMap<String, Object>(r);
                final var extraCopy = new LinkedHashMap<String, Object>(extra);
                extraCopy.remove("lines");
                copy.put("extra", extraCopy);
                original = SarifAdapter.clean(Json.write(copy), MAX_ORIGINAL);
            }
            findings.add(new SecurityFinding(tool + "-" + index, ruleId, category, severity, confidence, firstLine(message), message, location, null, null, tool,
                    fingerprint, List.of(), FindingStatus.OPEN, null, original));
        }
        return findings;
    }

    private static Severity severity(final Object value, final String tool, final int index) {
        if (value instanceof String s) {
            switch (s.toUpperCase(Locale.ROOT)) {
                case "ERROR", "HIGH" -> {
                    return Severity.HIGH;
                }
                case "WARNING", "MEDIUM" -> {
                    return Severity.MEDIUM;
                }
                case "INFO", "LOW" -> {
                    return Severity.LOW;
                }
                case "CRITICAL" -> {
                    return Severity.CRITICAL;
                }
                default -> {
                }
            }
        }
        throw new ToolException(tool + ": result " + index + " has the severity " + SarifAdapter.clean(String.valueOf(value), 40) + ", which Nabu does not know (ERROR, WARNING, INFO)");
    }

    private static String firstLine(final String text) {
        final var i = text.indexOf('\n');
        final var line = i < 0 ? text : text.substring(0, i);
        return line.length() > 200 ? line.substring(0, 200) : line;
    }
}
