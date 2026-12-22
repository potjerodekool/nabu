package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;

import java.util.HashMap;
import java.util.Map;

/** The base score of a CVSS v3.0 or v3.1 vector, and the severity that the score gives (the bands of the CVSS specification). */
public final class Cvss {

    private Cvss() {
    }

    /** The base score of {@code CVSS:3.x/AV:N/AC:L/...}, or -1 if the text is not a complete v3 vector (a v2 or v4 vector is not scored here). */
    public static double baseScore(final String vector) {
        if (vector == null || !(vector.startsWith("CVSS:3.0/") || vector.startsWith("CVSS:3.1/"))) {
            return -1;
        }
        final Map<String, String> m = new HashMap<>();
        for (final var part : vector.substring(9).split("/")) {
            final int colon = part.indexOf(':');
            if (colon < 1) {
                return -1;
            }
            m.put(part.substring(0, colon), part.substring(colon + 1));
        }
        final var av = switch (m.getOrDefault("AV", "")) { case "N" -> 0.85; case "A" -> 0.62; case "L" -> 0.55; case "P" -> 0.2; default -> -1; };
        final var ac = switch (m.getOrDefault("AC", "")) { case "L" -> 0.77; case "H" -> 0.44; default -> -1; };
        final boolean changed = m.getOrDefault("S", "").equals("C");
        if (!changed && !m.getOrDefault("S", "").equals("U")) {
            return -1;
        }
        final var pr = switch (m.getOrDefault("PR", "")) {
            case "N" -> 0.85;
            case "L" -> changed ? 0.68 : 0.62;
            case "H" -> changed ? 0.5 : 0.27;
            default -> -1;
        };
        final var ui = switch (m.getOrDefault("UI", "")) { case "N" -> 0.85; case "R" -> 0.62; default -> -1; };
        final var c = impact(m.getOrDefault("C", ""));
        final var i = impact(m.getOrDefault("I", ""));
        final var a = impact(m.getOrDefault("A", ""));
        if (av < 0 || ac < 0 || pr < 0 || ui < 0 || c < 0 || i < 0 || a < 0) {
            return -1;
        }
        final double iss = 1 - (1 - c) * (1 - i) * (1 - a);
        final double impact = changed ? 7.52 * (iss - 0.029) - 3.25 * Math.pow(iss - 0.02, 15) : 6.42 * iss;
        if (impact <= 0) {
            return 0;
        }
        final double exploitability = 8.22 * av * ac * pr * ui;
        return roundUp(Math.min(changed ? 1.08 * (impact + exploitability) : impact + exploitability, 10));
    }

    private static double impact(final String v) {
        return switch (v) { case "H" -> 0.56; case "L" -> 0.22; case "N" -> 0; default -> -1; };
    }

    /** The round-up of CVSS 3.1 (to one decimal, with the integer arithmetic of the specification so that 4.000000001 is 4.0). */
    static double roundUp(final double value) {
        final long i = Math.round(value * 100000);
        return i % 10000 == 0 ? i / 100000.0 : (Math.floor(i / 10000.0) + 1) / 10.0;
    }

    public static Severity severity(final double score) {
        if (score >= 9.0) {
            return Severity.CRITICAL;
        } else if (score >= 7.0) {
            return Severity.HIGH;
        } else if (score >= 4.0) {
            return Severity.MEDIUM;
        } else if (score > 0) {
            return Severity.LOW;
        }
        return Severity.INFO;
    }
}
