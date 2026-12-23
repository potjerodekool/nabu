package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.Confidence;
import io.github.potjerodekool.nabu.security.FindingCategory;
import io.github.potjerodekool.nabu.security.FindingStatus;
import io.github.potjerodekool.nabu.security.Fingerprints;
import io.github.potjerodekool.nabu.security.Location;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.osv.JsonReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The JSON of {@code hadolint --format json}: a list of {@code {"code": "DL3006", "level": "warning", "message": "...", "file": "Dockerfile", "line": 1, "column": 1}}. Hadolint checks
 * Dockerfiles (its own rules {@code DL...}, and ShellCheck rules {@code SC...} for the shell in {@code RUN}), so every finding is a {@link FindingCategory#CONFIGURATION}. The level maps to a
 * severity: <b>error is HIGH, warning MEDIUM, info LOW, style INFO</b>. An empty list is a run that found nothing. Anything that is not that list, an entry without a {@code code} or
 * {@code message}, or a level that is not one of the four makes the whole output unreadable (INCOMPLETE, never a pass). The output is untrusted: texts are cleaned and limited and paths made
 * relative. It was written from the documented output of Hadolint and is tested against that.
 */
public final class HadolintJsonAdapter {

    private static final int MAX_TEXT = 2000;

    private HadolintJsonAdapter() {
    }

    public static List<SecurityFinding> parse(final String text, final String tool, final FindingCategory ignored, final Path projectRoot) {
        final Object root;
        try {
            root = JsonReader.parse(text);
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + SarifAdapter.clean(e.getMessage(), 200) + ")");
        }
        if (!(root instanceof List<?> list)) {
            throw new ToolException(tool + ": the output is not the JSON of hadolint (a list of findings)");
        }
        if (list.size() > SarifAdapter.MAX_RESULTS) {
            throw new ToolException(tool + ": more than " + SarifAdapter.MAX_RESULTS + " results; the output is not used");
        }
        final var findings = new ArrayList<SecurityFinding>();
        int index = 0;
        for (final var item : list) {
            index++;
            if (!(item instanceof Map<?, ?>)) {
                throw new ToolException(tool + ": entry " + index + " is not an object");
            }
            final var e = JsonReader.object(item);
            if (!(e.get("code") instanceof String code) || code.isBlank()) {
                throw new ToolException(tool + ": entry " + index + " has no code");
            }
            if (!(e.get("message") instanceof String message) || message.isBlank()) {
                throw new ToolException(tool + ": entry " + index + " has no message");
            }
            final var ruleId = SarifAdapter.clean(code, 100);
            final var severity = severity(e.get("level"), tool, ruleId);
            int line = 0;
            if (e.get("line") instanceof Number n && n.longValue() > 0 && n.longValue() < 10_000_000) {
                line = n.intValue();
            }
            final var location = e.get("file") instanceof String file && !file.isBlank() ? new Location(SarifAdapter.relative(file, projectRoot), line) : null;
            final var cleaned = SarifAdapter.clean(message, MAX_TEXT);
            final var title = cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
            final var fingerprint = Fingerprints.of(FindingCategory.CONFIGURATION, ruleId, tool, null, null, location);
            findings.add(new SecurityFinding(tool + "-" + index, ruleId, FindingCategory.CONFIGURATION, severity, Confidence.MEDIUM, title, cleaned, location, null, null, tool,
                    fingerprint, List.of(), FindingStatus.OPEN, null, null));
        }
        return findings;
    }

    private static Severity severity(final Object value, final String tool, final String ruleId) {
        if (value instanceof String s) {
            switch (s.toLowerCase(Locale.ROOT)) {
                case "error" -> {
                    return Severity.HIGH;
                }
                case "warning" -> {
                    return Severity.MEDIUM;
                }
                case "info" -> {
                    return Severity.LOW;
                }
                case "style" -> {
                    return Severity.INFO;
                }
                default -> {
                }
            }
        }
        throw new ToolException(tool + ": " + ruleId + " has the level " + SarifAdapter.clean(String.valueOf(value), 40) + ", which Nabu does not know (error, warning, info, style)");
    }
}
