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
import java.util.Map;

/**
 * The JSON of checksec ({@code -o json}): a finding for every hardening property that an executable does not have, and one that says that the file
 * was looked at, so that a file that is left out of the output is seen. checksec exits with 0 also for a file that it cannot read, and then writes
 * "Error checking ..." as the value: that, and a property that is not in the output, is not an answer and makes the run incomplete.
 */
final class ChecksecJsonAdapter {

    /** The properties that a policy can require, and the checks of checksec that answer for each. */
    static final Map<String, List<String>> PROPERTIES = Map.of("pie", List.of("pie"), "relro", List.of("relro"), "nx", List.of("nx"),
            "canary", List.of("canary"), "no-rpath", List.of("rpath", "runpath"));

    static final String CHECKED = "hardening.checked";
    static final String RULE = "hardening.";

    private ChecksecJsonAdapter() {
    }

    static List<SecurityFinding> parse(final String text, final String tool, final Path projectRoot) {
        final Object root;
        try {
            root = JsonReader.parse(text);
        } catch (final RuntimeException e) {
            throw new ToolException(tool + ": the output is not JSON (" + SarifAdapter.clean(e.getMessage(), 200) + ")");
        }
        if (!(root instanceof List<?> files) || files.isEmpty()) {
            throw new ToolException(tool + ": the output is not the list of files of checksec");
        }
        final var findings = new ArrayList<SecurityFinding>();
        for (final var item : files) {
            if (!(item instanceof Map<?, ?>) || !(JsonReader.object(item).get("name") instanceof String name)
                    || !(JsonReader.object(item).get("checks") instanceof Map<?, ?> checks)) {
                throw new ToolException(tool + ": the output is not the list of files of checksec");
            }
            final var path = SarifAdapter.relative(name, projectRoot);
            findings.add(finding(tool, CHECKED, path, "checked", findings.size()));
            for (final var property : PROPERTIES.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
                final var values = new ArrayList<String>();
                boolean met = true;
                for (final var check : property.getValue()) {
                    final var answer = JsonReader.object(checks).get(check) instanceof Map<?, ?> m ? JsonReader.object(m) : Map.<String, Object>of();
                    if (!(answer.get("value") instanceof String value) || !(answer.get("status") instanceof String status) || value.startsWith("Error")) {
                        throw new ToolException(tool + " could not determine " + check + " of " + path + " (it reads ELF executables only)");
                    }
                    values.add(SarifAdapter.clean(value, 100));
                    met &= status.equals("green");
                }
                if (!met) {
                    findings.add(finding(tool, RULE + property.getKey(), path, String.join(", ", values), findings.size()));
                }
            }
        }
        return findings;
    }

    private static SecurityFinding finding(final String tool, final String rule, final String path, final String value, final int index) {
        final var location = new Location(path, 0);
        final var fingerprint = Fingerprints.of(FindingCategory.CONFIGURATION, rule, tool, null, null, location);
        return new SecurityFinding(tool + "-" + (index + 1), rule, FindingCategory.CONFIGURATION, Severity.INFO, Confidence.HIGH, rule,
                path + ": " + value, location, null, null, tool, fingerprint, List.of(), FindingStatus.OPEN, null, null);
    }
}
