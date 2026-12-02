package io.github.potjerodekool.nabu.build.resolve;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * What a dependency says about the version it wants. Three ways to write it:
 * <ul>
 *   <li>{@code 1.2.3}: that version. It is the one that is used (Maven calls it a soft requirement: another dependency
 *       nearer to the project may name another version, which the resolver decides).</li>
 *   <li>{@code >=2.15.0, <3.0.0}: constraints with {@code >=}, {@code >}, {@code <=}, {@code <} and {@code =}, all of which
 *       must hold. The highest available version that fits is used.</li>
 *   <li>The notation of Maven: {@code [1.0]} exactly 1.0, {@code [1.2,1.3]}, {@code [1.0,2.0)}, {@code [1.5,)}, {@code (,1.0]},
 *       and a union of these: {@code (,1.0],[1.2,)}.</li>
 * </ul>
 * A snapshot is never chosen from a range, and a pre-release (alpha, beta, milestone, rc) only when a bound of the range is one.
 */
public final class VersionRange {

    private final String text;
    private final Version recommended;
    private final List<Restriction> restrictions;

    private VersionRange(final String text, final Version recommended, final List<Restriction> restrictions) {
        this.text = text;
        this.recommended = recommended;
        this.restrictions = restrictions;
    }

    /** One interval; a missing bound is open to infinity. */
    record Restriction(Version lower, boolean lowerInclusive, Version upper, boolean upperInclusive) {

        boolean contains(final Version v) {
            if (lower != null) {
                final int c = v.compareTo(lower);
                if (c < 0 || (c == 0 && !lowerInclusive)) {
                    return false;
                }
            }
            if (upper != null) {
                final int c = v.compareTo(upper);
                return c < 0 || (c == 0 && upperInclusive);
            }
            return true;
        }
    }

    public static VersionRange parse(final String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("a version cannot be empty");
        }
        final String s = text.strip();
        final char first = s.charAt(0);
        if (first == '[' || first == '(') {
            return new VersionRange(s, null, parseMaven(s));
        }
        if (first == '<' || first == '>' || first == '=') {
            return new VersionRange(s, null, List.of(parseConstraints(s)));
        }
        if (s.indexOf(',') >= 0 || s.indexOf('*') >= 0 || s.indexOf(' ') >= 0 || s.indexOf('[') >= 0 || s.indexOf(']') >= 0
                || s.indexOf('(') >= 0 || s.indexOf(')') >= 0) {
            throw new IllegalArgumentException("not a version or a range of versions: \"" + s + "\"");
        }
        return new VersionRange(s, Version.parse(s), List.of());
    }

    /** True for a plain version: no range, it is the version that is used. */
    public boolean isPlain() {
        return recommended != null;
    }

    /** The version of a plain requirement; null for a range. */
    public Version recommended() {
        return recommended;
    }

    public boolean contains(final Version version) {
        if (recommended != null) {
            return recommended.equals(version);
        }
        return restrictions.stream().anyMatch(r -> r.contains(version));
    }

    /**
     * The version to use. A plain version is that version (it does not have to be in {@code available}); for a range the highest
     * of {@code available} that fits, or empty when none does.
     */
    public Optional<Version> select(final Collection<Version> available) {
        if (recommended != null) {
            return Optional.of(recommended);
        }
        // a pre-release (alpha, beta, rc, snapshot) is chosen only when a bound of the range is one itself
        final boolean pre = restrictions.stream().anyMatch(r ->
                (r.lower() != null && r.lower().isPreRelease()) || (r.upper() != null && r.upper().isPreRelease()));
        return available.stream()
                .filter(v -> pre || !v.isPreRelease())
                .filter(v -> !v.isSnapshot())
                .filter(this::contains)
                .max(Version::compareTo);
    }

    @Override
    public String toString() {
        return text;
    }

    // >=2.15.0, <3.0.0

    private static Restriction parseConstraints(final String s) {
        Version lower = null;
        boolean lowerInclusive = false;
        Version upper = null;
        boolean upperInclusive = false;

        for (final String part : s.split(",", -1)) {
            final String constraint = part.strip();
            final String operator = constraint.startsWith(">=") ? ">=" : constraint.startsWith("<=") ? "<="
                    : constraint.startsWith("==") ? "==" : constraint.startsWith(">") ? ">" : constraint.startsWith("<") ? "<"
                    : constraint.startsWith("=") ? "=" : null;
            if (operator == null) {
                throw new IllegalArgumentException("expected an operator (>=, >, <=, <, =) before the version in \"" + constraint
                        + "\" (in \"" + s + "\")");
            }
            final String number = constraint.substring(operator.length()).strip();
            if (number.isEmpty()) {
                throw new IllegalArgumentException("the version is missing after " + operator + " in \"" + s + "\"");
            }
            final Version v = Version.parse(number);
            switch (operator) {
                case ">=", ">" -> {
                    final boolean inclusive = operator.equals(">=");
                    final int c = lower == null ? 1 : v.compareTo(lower);
                    if (c > 0 || (c == 0 && !inclusive)) {
                        lower = v;
                        lowerInclusive = inclusive;
                    }
                }
                case "<=", "<" -> {
                    final boolean inclusive = operator.equals("<=");
                    final int c = upper == null ? -1 : v.compareTo(upper);
                    if (c < 0 || (c == 0 && !inclusive)) {
                        upper = v;
                        upperInclusive = inclusive;
                    }
                }
                default -> { // = and ==
                    if (lower == null || v.compareTo(lower) > 0) {
                        lower = v;
                        lowerInclusive = true;
                    }
                    if (upper == null || v.compareTo(upper) < 0) {
                        upper = v;
                        upperInclusive = true;
                    }
                }
            }
        }
        return checked(new Restriction(lower, lowerInclusive, upper, upperInclusive), s);
    }

    // [1.0,2.0), (,1.0], [1.5,) and a union of those

    private static List<Restriction> parseMaven(final String s) {
        final List<Restriction> result = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            final char open = s.charAt(i);
            if (open != '[' && open != '(') {
                throw new IllegalArgumentException("expected [ or ( at position " + i + " in \"" + s + "\"");
            }
            int end = -1;
            for (int j = i + 1; j < s.length(); j++) {
                if (s.charAt(j) == ']' || s.charAt(j) == ')') {
                    end = j;
                    break;
                }
            }
            if (end < 0) {
                throw new IllegalArgumentException("the range is not closed (] or )) in \"" + s + "\"");
            }
            final char close = s.charAt(end);
            final String body = s.substring(i + 1, end);
            final int comma = body.indexOf(',');
            if (comma < 0) {
                if (open != '[' || close != ']') {
                    throw new IllegalArgumentException("a single version must be written [1.0], not " + s.substring(i, end + 1));
                }
                final Version v = Version.parse(body.strip());
                result.add(new Restriction(v, true, v, true));
            } else {
                if (body.indexOf(',', comma + 1) >= 0) {
                    throw new IllegalArgumentException("a range has two bounds at most: " + s.substring(i, end + 1));
                }
                final String low = body.substring(0, comma).strip();
                final String high = body.substring(comma + 1).strip();
                if (low.isEmpty() && high.isEmpty()) {
                    throw new IllegalArgumentException("a range needs a bound: " + s.substring(i, end + 1));
                }
                result.add(checked(new Restriction(low.isEmpty() ? null : Version.parse(low), open == '[',
                        high.isEmpty() ? null : Version.parse(high), close == ']'), s));
            }
            i = end + 1;
            while (i < s.length() && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
                i++;
            }
        }
        return List.copyOf(result);
    }

    private static Restriction checked(final Restriction r, final String text) {
        if (r.lower() != null && r.upper() != null) {
            final int c = r.lower().compareTo(r.upper());
            if (c > 0 || (c == 0 && !(r.lowerInclusive() && r.upperInclusive()))) {
                throw new IllegalArgumentException("no version fits in \"" + text + "\": the lower bound is above the upper bound");
            }
        }
        return r;
    }
}
