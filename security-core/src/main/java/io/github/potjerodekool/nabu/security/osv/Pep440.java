package io.github.potjerodekool.nabu.security.osv;

import java.math.BigInteger;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The order of versions of Python (<a href="https://peps.python.org/pep-0440/">PEP 440</a>): {@code 1.0.dev1 < 1.0a1 < 1.0rc1 < 1.0 < 1.0.post1}. A
 * version that is not one of these (in advisories: {@code 0}) sorts as the lowest.
 */
final class Pep440 {

    private static final Pattern VERSION = Pattern.compile("v?(?:(\\d+)!)?(\\d+(?:\\.\\d+)*)"
            + "(?:[._-]?(a|b|c|rc|alpha|beta|preview|pre)[._-]?(\\d*))?"
            + "(?:-(\\d+)|[._-]?(post|rev|r)[._-]?(\\d*))?"
            + "(?:[._-]?(dev)[._-]?(\\d*))?"
            + "(?:\\+([a-z0-9]+(?:[._-][a-z0-9]+)*))?");

    private static final int NONE_LOW = -1;
    private static final int NONE_HIGH = 9;

    private record Key(BigInteger epoch, String[] release, int preRank, BigInteger pre, int postRank, BigInteger post, int devRank, BigInteger dev,
                       String local) {
    }

    private Pep440() {
    }

    static int compare(final String a, final String b) {
        final var x = key(a);
        final var y = key(b);
        int c = x.epoch().compareTo(y.epoch());
        for (int i = 0; c == 0 && i < Math.max(x.release().length, y.release().length); i++) {
            c = number(i < x.release().length ? x.release()[i] : "0").compareTo(number(i < y.release().length ? y.release()[i] : "0"));
        }
        c = c != 0 ? c : Integer.compare(x.preRank(), y.preRank());
        c = c != 0 ? c : x.pre().compareTo(y.pre());
        c = c != 0 ? c : Integer.compare(x.postRank(), y.postRank());
        c = c != 0 ? c : x.post().compareTo(y.post());
        c = c != 0 ? c : Integer.compare(x.devRank(), y.devRank());
        c = c != 0 ? c : x.dev().compareTo(y.dev());
        return c != 0 ? c : x.local().compareTo(y.local());
    }

    private static Key key(final String version) {
        final var m = VERSION.matcher(version.strip().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return new Key(BigInteger.ZERO, new String[]{"0"}, NONE_LOW, BigInteger.ZERO, NONE_LOW, BigInteger.ZERO, NONE_LOW, BigInteger.ZERO, "");
        }
        final var post = m.group(5) != null ? m.group(5) : m.group(6) != null ? m.group(7) : null;
        final boolean dev = m.group(8) != null;
        final int preRank;
        if (m.group(3) != null) {
            preRank = switch (m.group(3)) {
                case "a", "alpha" -> 0;
                case "b", "beta" -> 1;
                default -> 2;
            };
        } else {
            // a development release of the release itself comes before its pre-releases
            preRank = post == null && dev ? NONE_LOW : NONE_HIGH;
        }
        return new Key(number(m.group(1)), m.group(2).split("\\."), preRank, number(m.group(4)), post == null ? NONE_LOW : 0, number(post),
                dev ? 0 : NONE_HIGH, number(m.group(9)), m.group(10) == null ? "" : m.group(10));
    }

    private static BigInteger number(final String text) {
        return text == null || text.isEmpty() ? BigInteger.ZERO : new BigInteger(text);
    }
}
