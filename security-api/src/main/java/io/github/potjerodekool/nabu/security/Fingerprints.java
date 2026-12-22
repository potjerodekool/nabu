package io.github.potjerodekool.nabu.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The fingerprint of a finding: a SHA-256 over the parts that make it the same finding between scans (category, rule, tool, vulnerability,
 * component and the path of the location). The line, the title and the severity are not in it: they can change while the finding stays.
 */
public final class Fingerprints {

    private Fingerprints() {
    }

    public static String of(final FindingCategory category,
                            final String ruleId,
                            final String sourceTool,
                            final String vulnerabilityId,
                            final String componentId,
                            final Location location) {
        final var text = String.join("\u0000",
                "nabu-fingerprint-1",
                category.name(),
                nullToEmpty(ruleId),
                nullToEmpty(sourceTool),
                nullToEmpty(vulnerabilityId),
                nullToEmpty(componentId),
                location == null ? "" : location.path());
        try {
            final var digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nullToEmpty(final String s) {
        return s == null ? "" : s;
    }
}
