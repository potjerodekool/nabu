package io.github.potjerodekool.nabu.security.osv;

import java.math.BigInteger;

/**
 * The order of <a href="https://semver.org">Semantic Versioning 2.0.0</a>, which npm and Cargo use. It differs from the order of Maven where it
 * matters: every pre-release ({@code 1.0.0-next.1}) comes before its release. A version that leaves out numbers counts them as 0, so that the
 * {@code 0} of OSV (from the start) is the lowest; build metadata ({@code +...}) is not compared.
 */
final class SemVer {

    private SemVer() {
    }

    static int compare(final String a, final String b) {
        final var x = strip(a);
        final var y = strip(b);
        final var coreX = core(x);
        final var coreY = core(y);
        for (int i = 0; i < Math.max(coreX.length, coreY.length); i++) {
            final int c = number(i < coreX.length ? coreX[i] : "0").compareTo(number(i < coreY.length ? coreY[i] : "0"));
            if (c != 0) {
                return c;
            }
        }
        final var preX = pre(x);
        final var preY = pre(y);
        if (preX == null || preY == null) {
            return preX == null ? (preY == null ? 0 : 1) : -1;
        }
        for (int i = 0; i < Math.min(preX.length, preY.length); i++) {
            final boolean numberX = preX[i].matches("\\d+");
            final boolean numberY = preY[i].matches("\\d+");
            final int c = numberX && numberY ? number(preX[i]).compareTo(number(preY[i]))
                    : numberX != numberY ? (numberX ? -1 : 1) : preX[i].compareTo(preY[i]);
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(preX.length, preY.length);
    }

    private static String strip(final String version) {
        var v = version.strip();
        v = v.startsWith("v") ? v.substring(1) : v;
        final int plus = v.indexOf('+');
        return plus >= 0 ? v.substring(0, plus) : v;
    }

    private static String[] core(final String v) {
        final int dash = v.indexOf('-');
        return (dash >= 0 ? v.substring(0, dash) : v).split("\\.");
    }

    private static String[] pre(final String v) {
        final int dash = v.indexOf('-');
        return dash >= 0 ? v.substring(dash + 1).split("\\.") : null;
    }

    private static BigInteger number(final String text) {
        return text.matches("\\d+") ? new BigInteger(text) : BigInteger.ZERO;
    }
}
