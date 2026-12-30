package io.github.potjerodekool.nabu.security.code;

import org.objectweb.asm.tree.analysis.Value;

import java.util.Set;
import java.util.TreeSet;

/**
 * What is known of a value while a method is analysed: which input it may come from, and which objects it may refer to (an allocation or a
 * parameter), so that what is put into a {@code StringBuilder} or an array is seen through every variable that holds it.
 */
record Taint(int size, Set<String> sources, Set<Integer> objects) implements Value {

    static final Taint ONE = new Taint(1, Set.of(), Set.of());
    static final Taint TWO = new Taint(2, Set.of(), Set.of());

    static Taint clean(final int size) {
        return size == 2 ? TWO : ONE;
    }

    @Override
    public int getSize() {
        return size;
    }

    boolean tainted() {
        return !sources.isEmpty();
    }

    Taint with(final Set<String> more) {
        return more.isEmpty() || sources.containsAll(more) ? this : new Taint(size, union(sources, more), objects);
    }

    static <E> Set<E> union(final Set<E> a, final Set<E> b) {
        final var result = new TreeSet<E>(a);
        result.addAll(b);
        return Set.copyOf(result);
    }
}
