package io.github.potjerodekool.nabu.security.osv;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// A copy of io.github.potjerodekool.nabu.build.resolve.Version: Nabu Secure does not depend on the build; VersionCrossCheckTest in the
// build module keeps the two in step.
/**
 * A version with the ordering of Maven (the algorithm of {@code ComparableVersion}), so that the highest version of a
 * repository is the same one Maven would choose: {@code 1.0 = 1 = 1.0.0}, {@code 1.2 < 1.10},
 * {@code 1.0-alpha1 < 1.0-beta1 < 1.0-rc1 < 1.0-SNAPSHOT < 1.0 < 1.0-sp1 < 1.0.1}, {@code 1.0 < 1.0-1}.
 * A qualifier that is not known sorts after the release, in alphabetical order.
 */
public final class Version implements Comparable<Version> {

    private static final List<String> QUALIFIERS = List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");
    private static final Map<String, String> ALIASES = Map.of("ga", "", "final", "", "release", "", "cr", "rc");
    private static final String RELEASE_INDEX = String.valueOf(QUALIFIERS.indexOf(""));

    private final String text;
    private final ListItem items;

    private Version(final String text, final ListItem items) {
        this.text = text;
        this.items = items;
    }

    public static Version parse(final String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("a version cannot be empty");
        }
        final String version = text.strip().toLowerCase(Locale.ROOT);
        for (int i = 0; i < version.length(); i++) {
            final char c = version.charAt(i);
            if (!(Character.isLetterOrDigit(c) && c < 128) && c != '.' && c != '-' && c != '_' && c != '+') {
                throw new IllegalArgumentException("not a version: \"" + text.strip() + "\" (a version has letters, digits and . - _ + only)");
            }
        }
        final ListItem root = new ListItem();
        ListItem list = root;
        final Deque<ListItem> stack = new ArrayDeque<>();
        stack.push(list);

        boolean isDigit = false;
        int start = 0;
        for (int i = 0; i < version.length(); i++) {
            final char c = version.charAt(i);
            if (c == '.') {
                list.add(i == start ? IntItem.ZERO : parseItem(isDigit, version.substring(start, i)));
                start = i + 1;
            } else if (c == '-') {
                list.add(i == start ? IntItem.ZERO : parseItem(isDigit, version.substring(start, i)));
                start = i + 1;
                final ListItem next = new ListItem();
                list.add(next);
                list = next;
                stack.push(list);
            } else if (Character.isDigit(c)) {
                if (!isDigit && i > start) {
                    // 1.0.0.X1 < 1.0.0-X2: a qualifier after a dot counts as one after a dash
                    if (!list.isEmpty()) {
                        final ListItem sub = new ListItem();
                        list.add(sub);
                        list = sub;
                        stack.push(list);
                    }
                    list.add(new StringItem(version.substring(start, i), true));
                    start = i;
                    final ListItem next = new ListItem();
                    list.add(next);
                    list = next;
                    stack.push(list);
                }
                isDigit = true;
            } else {
                if (isDigit && i > start) {
                    list.add(parseItem(true, version.substring(start, i)));
                    start = i;
                    final ListItem next = new ListItem();
                    list.add(next);
                    list = next;
                    stack.push(list);
                }
                isDigit = false;
            }
        }
        if (version.length() > start) {
            if (!isDigit && !list.isEmpty()) {
                final ListItem sub = new ListItem();
                list.add(sub);
                list = sub;
                stack.push(list);
            }
            list.add(parseItem(isDigit, version.substring(start)));
        }
        while (!stack.isEmpty()) {
            stack.pop().normalize();
        }
        return new Version(text.strip(), root);
    }

    private static Item parseItem(final boolean digit, final String text) {
        return digit ? new IntItem(new BigInteger(text)) : new StringItem(text, false);
    }

    /** A snapshot is not a release: a range does not pick one unless it is asked for by name. */
    public boolean isSnapshot() {
        return text.toLowerCase(Locale.ROOT).endsWith("snapshot");
    }

    /** Alpha, beta, milestone, release candidate or snapshot: a version that comes before its own release. */
    public boolean isPreRelease() {
        return items.hasQualifierBeforeRelease();
    }

    @Override
    public int compareTo(final Version other) {
        return items.compareTo(other.items);
    }

    @Override
    public boolean equals(final Object o) {
        return o instanceof Version v && compareTo(v) == 0;
    }

    @Override
    public int hashCode() {
        return items.toString().hashCode();
    }

    /** The version as it was written. */
    @Override
    public String toString() {
        return text;
    }

    // The items: a number, a qualifier, or a nested list (what follows a dash, or a change from digits to letters)

    private sealed interface Item permits IntItem, StringItem, ListItem {
        int compareTo(Item other); // other == null: compare with the end of the other version

        boolean isNull();
    }

    private record IntItem(BigInteger value) implements Item {
        static final IntItem ZERO = new IntItem(BigInteger.ZERO);

        @Override
        public int compareTo(final Item other) {
            return switch (other) {
                case null -> value.signum() == 0 ? 0 : 1;
                case IntItem i -> value.compareTo(i.value);
                case StringItem s -> 1;
                case ListItem l -> 1;
            };
        }

        @Override
        public boolean isNull() {
            return value.signum() == 0;
        }

        @Override
        public String toString() {
            return value.toString();
        }
    }

    private static final class StringItem implements Item {
        private final String value;

        StringItem(final String text, final boolean followedByDigit) {
            String v = text;
            if (followedByDigit && v.length() == 1) {
                v = switch (v.charAt(0)) {
                    case 'a' -> "alpha";
                    case 'b' -> "beta";
                    case 'm' -> "milestone";
                    default -> v;
                };
            }
            this.value = ALIASES.getOrDefault(v, v);
        }

        private static String comparable(final String qualifier) {
            final int i = QUALIFIERS.indexOf(qualifier);
            return i == -1 ? QUALIFIERS.size() + "-" + qualifier : String.valueOf(i);
        }

        @Override
        public int compareTo(final Item other) {
            return switch (other) {
                case null -> comparable(value).compareTo(RELEASE_INDEX);
                case IntItem i -> -1;
                case StringItem s -> comparable(value).compareTo(comparable(s.value));
                case ListItem l -> -1;
            };
        }

        @Override
        public boolean isNull() {
            return value.isEmpty();
        }

        @Override
        public String toString() {
            return value;
        }
    }

    private static final class ListItem extends ArrayList<Item> implements Item {

        boolean hasQualifierBeforeRelease() {
            for (final Item item : this) {
                if (item instanceof StringItem s && StringItem.comparable(s.value).compareTo(RELEASE_INDEX) < 0) {
                    return true;
                }
                if (item instanceof ListItem l && l.hasQualifierBeforeRelease()) {
                    return true;
                }
            }
            return false;
        }

        void normalize() {
            for (int i = size() - 1; i >= 0; i--) {
                final Item last = get(i);
                if (last.isNull()) {
                    remove(i);
                } else if (!(last instanceof ListItem)) {
                    break;
                }
            }
        }

        @Override
        public boolean isNull() {
            return isEmpty();
        }

        @Override
        public int compareTo(final Item other) {
            return switch (other) {
                case null -> {
                    for (final Item item : this) {          // the whole list, not only the first item (MNG-6964)
                        final int result = item.compareTo(null);
                        if (result != 0) {
                            yield result;
                        }
                    }
                    yield 0;
                }
                case IntItem i -> -1;
                case StringItem s -> 1;
                case ListItem l -> {
                    final int n = Math.max(size(), l.size());
                    for (int i = 0; i < n; i++) {
                        final Item left = i < size() ? get(i) : null;
                        final Item right = i < l.size() ? l.get(i) : null;
                        final int result = left == null ? (right == null ? 0 : -1 * right.compareTo(null)) : left.compareTo(right);
                        if (result != 0) {
                            yield result;
                        }
                    }
                    yield 0;
                }
            };
        }

        @Override
        public boolean equals(final Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }

        @Override
        public String toString() {
            final StringBuilder sb = new StringBuilder();
            for (final Item item : this) {
                if (sb.length() > 0) {
                    sb.append(item instanceof ListItem ? '-' : '.');
                }
                sb.append(item);
            }
            return "(" + sb + ")";
        }
    }
}
