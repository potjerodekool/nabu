package io.github.potjerodekool.nabu.nativeimage;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Makes a Java source that shows a failure smaller: it leaves out statements and members, and unwraps blocks, as long as the
 * failure stays. It knows only lines and braces, which is enough for the sources of {@link RandomPrograms}.
 * <p>
 * Whether a source compiles is cheap to ask and whether it fails is not: building an executable takes more than a minute. So the
 * smaller sources that compile are asked about many at a time, to share one executable.
 */
final class ProgramReducer {

    /**
     * A block of lines: the lines that open its parts, as {@code if} and {@code else}, and the line that closes it. A single line is
     * a node without parts.
     */
    private static final class Node {
        private int first;
        private int last;
        private final List<Part> parts = new ArrayList<>();
    }

    private static final class Part {
        private final int from;
        private int to;
        private final List<Node> statements = new ArrayList<>();

        private Part(final int from) {
            this.from = from;
        }
    }

    private ProgramReducer() {
    }

    /**
     * @param source   a source for which the failure holds
     * @param compiles whether a smaller source compiles
     * @param fail     for each of some sources that compile, whether it fails in the same way
     * @param batch    the most sources to ask {@code fail} about at a time
     * @param millis   after this time no more sources are asked about, and the smallest one found is the answer
     */
    static String reduce(final String source, final Predicate<String> compiles, final Function<List<String>, List<Boolean>> fail,
            final int batch, final long millis) {
        final long deadline = System.currentTimeMillis() + millis;
        List<String> lines = source.lines().filter(line -> !line.isBlank()).toList();
        final var tried = new HashSet<String>();
        BitSet together = null;
        while (System.currentTimeMillis() < deadline) {
            final var removals = removals(lines);
            if (together != null) {
                removals.addFirst(together);
                together = null;
            }
            final var asked = new ArrayList<BitSet>();
            final var sources = new ArrayList<String>();
            for (final var removal : removals) {
                final String smaller = without(lines, removal);
                if (sources.size() < batch && tried.add(smaller) && compiles.test(smaller)) {
                    asked.add(removal);
                    sources.add(smaller);
                }
            }
            if (sources.isEmpty()) {
                break;
            }
            final var failing = fail.apply(sources);
            final var successful = new ArrayList<BitSet>();
            for (int i = 0; i < asked.size(); i++) {
                if (failing.get(i)) {
                    successful.add(asked.get(i));
                }
            }
            if (successful.isEmpty()) {
                continue;
            }
            successful.sort(Comparator.comparingInt(BitSet::cardinality).reversed());
            final var taken = successful.getFirst();
            final var all = (BitSet) taken.clone();
            for (final var other : successful) {
                if (!other.intersects(all)) {
                    all.or(other);
                }
            }
            if (!all.equals(taken)) {
                // what can be left out one by one often can be left out together: asked about first in the next round
                together = renumber(all, taken, lines.size());
            }
            lines = without(lines, taken).lines().toList();
        }
        return String.join("\n", lines) + "\n";
    }

    /** What of {@code all} stays to be removed, as line numbers after {@code removed} is gone. */
    private static BitSet renumber(final BitSet all, final BitSet removed, final int lines) {
        final var result = new BitSet();
        for (int i = 0, now = 0; i < lines; i++) {
            if (!removed.get(i)) {
                result.set(now++, all.get(i));
            }
        }
        return result;
    }

    private static String without(final List<String> lines, final BitSet removal) {
        final var text = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (!removal.get(i)) {
                text.append(lines.get(i)).append('\n');
            }
        }
        return text.toString();
    }

    /** The ways to make the source smaller, the ones that leave out most first. */
    private static List<BitSet> removals(final List<String> lines) {
        final var removals = new ArrayList<BitSet>();
        collect(parse(lines), removals);
        removals.sort(Comparator.comparingInt(BitSet::cardinality).reversed());
        return removals;
    }

    private static void collect(final List<Node> siblings, final List<BitSet> removals) {
        for (int length = siblings.size(); length > 0; length /= 2) {
            // from the end: what is later uses what is earlier
            for (int end = siblings.size(); end > 0; end -= length) {
                final var removal = new BitSet();
                removal.set(siblings.get(Math.max(0, end - length)).first, siblings.get(end - 1).last + 1);
                removals.add(removal);
            }
        }
        for (final var node : siblings) {
            for (final var part : node.parts) {
                if (!part.statements.isEmpty()) {
                    // the statements of one part in the place of the block
                    final var removal = new BitSet();
                    removal.set(node.first, node.last + 1);
                    removal.clear(part.from, part.to);
                    removals.add(removal);
                    collect(part.statements, removals);
                }
            }
        }
    }

    private static List<Node> parse(final List<String> lines) {
        final var roots = new ArrayList<Node>();
        final var open = new ArrayList<Node>();
        for (int i = 0; i < lines.size(); i++) {
            final String line = lines.get(i).strip();
            final int depth = depth(line);
            final List<Node> into = open.isEmpty() ? roots : open.getLast().parts.getLast().statements;
            if (depth > 0) {
                final var block = new Node();
                block.first = i;
                block.parts.add(new Part(i + 1));
                into.add(block);
                open.add(block);
            } else if (depth < 0) {
                final var block = open.removeLast();
                block.parts.getLast().to = i;
                block.last = i;
            } else if (line.startsWith("}") && line.endsWith("{")) {
                open.getLast().parts.getLast().to = i;
                open.getLast().parts.add(new Part(i + 1));
            } else {
                final var single = new Node();
                single.first = i;
                single.last = i;
                into.add(single);
            }
        }
        if (!open.isEmpty()) {
            throw new IllegalArgumentException("a block is not closed: " + lines.get(open.getLast().first));
        }
        return roots;
    }

    /** How many more braces the line opens than it closes, outside string and character literals. */
    private static int depth(final String line) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            final char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
        return depth;
    }
}
