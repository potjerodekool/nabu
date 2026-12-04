package io.github.potjerodekool.nabu.tree;

import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.tree.expression.AnnotationTree;

import java.util.ArrayList;
import java.util.List;

/**
 * A container for annotations and flags.
 */
public class Modifiers {

    private final List<AnnotationTree> annotations = new ArrayList<>();
    private long flags;

    public Modifiers() {
        this.flags = 0;
    }

    public Modifiers(final long flags) {
        this(List.of(), flags);
    }

    public Modifiers(final List<? extends AnnotationTree> annotations,
                     final long flags) {
        this.annotations.addAll(annotations);
        this.flags = flags;
    }

    public Modifiers with(final long flag) {
        final var newFlags = flags + flag;

        return new Modifiers(
                annotations,
                newFlags
        );
    }

    /** Adds flags that are not there yet, for a transformation of the tree before the classes are entered. */
    public void addFlags(final long flags) {
        this.flags |= flags;
    }

    /** Takes flags away, for a transformation of the tree before the classes are entered. */
    public void clearFlags(final long flags) {
        this.flags &= ~flags;
    }

    public List<AnnotationTree> getAnnotations() {
        return annotations;
    }

    public long getFlags() {
        return flags;
    }

    public boolean hasFlag(final long flag) {
        return (flags & flag) != 0;
    }

    public boolean hasAccessModifier() {
        return hasFlag(Flags.PUBLIC)
                || hasFlag(Flags.PROTECTED)
                || hasFlag(Flags.PRIVATE);
    }
}
