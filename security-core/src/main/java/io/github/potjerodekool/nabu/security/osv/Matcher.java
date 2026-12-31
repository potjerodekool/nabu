package io.github.potjerodekool.nabu.security.osv;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Whether a version of a package is affected by an advisory. The rules are those of OSV: a version is affected if it is in the list of
 * {@code versions}, or in a range. In a range the events are put in order of version and read one by one: {@code introduced} (from this
 * version, {@code 0} is the lowest) starts the affected part, {@code fixed} (from this version) and {@code last_affected} (after this
 * version) end it. The versions are compared as Maven does, also in {@code SEMVER} ranges (which is the same for the versions that
 * semantic versioning gives, and is the order that the build uses for the others).
 */
public final class Matcher {

    private Matcher() {
    }

    /** What matched: the advisory and the versions in which it is fixed (the first one above the version in each range, may be empty). */
    public record Match(Advisory advisory, List<String> fixedIn) {
    }

    /** @return null if the version is not affected */
    public static Match match(final Advisory advisory, final String packageName, final String version) {
        return match(Ecosystem.MAVEN, advisory, packageName, version);
    }

    /** As {@link #match(Advisory, String, String)}, with the order of versions of the ecosystem: PEP 440 for PyPI, SemVer for the others. */
    public static Match match(final Ecosystem ecosystem, final Advisory advisory, final String packageName, final String version) {
        final java.util.Comparator<String> order = switch (ecosystem) {
            case MAVEN -> (a, b) -> sortKey(a).compareTo(sortKey(b));
            case PYPI -> Pep440::compare;
            default -> SemVer::compare;
        };
        try {
            if (ecosystem == Ecosystem.MAVEN) {
                Version.parse(version);
            }
        } catch (final IllegalArgumentException e) {
            return null;
        }
        boolean affected = false;
        final var fixed = new ArrayList<String>();
        for (final var a : advisory.affected()) {
            if (!a.name().equals(packageName)) {
                continue;
            }
            if (a.versions().contains(version)) {
                affected = true;
            }
            for (final var range : a.ranges()) {
                if (inRange(range, version, order)) {
                    affected = true;
                    final var fix = firstFixedAbove(range, version, order);
                    if (fix != null && !fixed.contains(fix)) {
                        fixed.add(fix);
                    }
                }
            }
        }
        return affected ? new Match(advisory, fixed) : null;
    }

    static boolean inRange(final Advisory.Range range, final String v, final Comparator<String> order) {
        final var events = new ArrayList<Advisory.Event>();
        for (final var e : range.events()) {
            if (!e.kind().equals("limit")) {
                events.add(e);
            }
        }
        events.sort(Comparator.comparing(Advisory.Event::version, order).thenComparing(e -> rank(e.kind())));
        boolean affected = false;
        for (final var e : events) {
            final var at = e.version();
            switch (e.kind()) {
                case "introduced" -> {
                    if (order.compare(v, at) >= 0) {
                        affected = true;
                    }
                }
                case "fixed" -> {
                    if (order.compare(v, at) >= 0) {
                        affected = false;
                    }
                }
                case "last_affected" -> {
                    if (order.compare(v, at) > 0) {
                        affected = false;
                    }
                }
                default -> {
                }
            }
        }
        return affected;
    }

    private static String firstFixedAbove(final Advisory.Range range, final String v, final Comparator<String> order) {
        String best = null;
        for (final var e : range.events()) {
            if (!e.kind().equals("fixed")) {
                continue;
            }
            if (order.compare(e.version(), v) > 0 && (best == null || order.compare(e.version(), best) < 0)) {
                best = e.version();
            }
        }
        return best;
    }

    /** {@code 0} is the lowest version; a version that cannot be read sorts as 0 (it can only widen what is reported, never narrow it). */
    private static Version sortKey(final String version) {
        try {
            return Version.parse(version);
        } catch (final IllegalArgumentException e) {
            return Version.parse("0");
        }
    }

    private static int rank(final String kind) {
        return kind.equals("introduced") ? 0 : 1;
    }
}
