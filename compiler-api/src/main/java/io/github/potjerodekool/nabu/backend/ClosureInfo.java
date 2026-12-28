package io.github.potjerodekool.nabu.backend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * What the closure of a native build knows about the methods it reached, for the backend to say why a called method has
 * no implementation and who calls it. The compiler fills it, the backend reads it; a build replaces what an earlier one
 * left.
 */
public final class ClosureInfo {

    /** What the closure found for a method, the most telling kind last. */
    public enum Kind {
        /** It has a body. */
        BODY,
        /** Abstract: only reached through dispatch, to the implementation of a subclass. */
        ABSTRACT,
        /** The method was not found, or the class is excluded or has no code of its own here. */
        MISSING,
        /** The class is not on the class path: the JVM fails too, with NoClassDefFoundError. */
        ABSENT,
        /** Replaced by a body that throws UnsupportedOperationException. */
        UNSUPPORTED,
        /** Declared native. */
        NATIVE,
        /** A MethodHandle or VarHandle invocation with a signature of its own. */
        POLYMORPHIC
    }

    /** The kind of a method and the node of the call graph it was found as. */
    public record Method(Kind kind, String node) {
    }

    private static final Map<String, Method> METHODS = new HashMap<>();
    private static Function<String, List<String>> paths = node -> List.of();

    private ClosureInfo() {
    }

    public static synchronized void reset(final Function<String, List<String>> pathOfNode) {
        METHODS.clear();
        paths = pathOfNode;
    }

    /** @param symbol the JDK name of the method, {@code pkg.Owner_member}, without the suffix of an overload. */
    public static synchronized void add(final String symbol, final Kind kind, final String node) {
        METHODS.merge(symbol, new Method(kind, node),
                (old, now) -> now.kind().compareTo(old.kind()) > 0 ? now : old);
    }

    /** The method of a symbol of the backend, which may end in the suffix of an overload; null when not reached. */
    public static synchronized Method find(final String symbol) {
        String name = symbol;
        while (true) {
            final Method method = METHODS.get(name);
            if (method != null) {
                return method;
            }
            final int suffix = name.lastIndexOf('$');
            if (suffix < 0 || suffix < name.lastIndexOf('_')) {
                return null;
            }
            name = name.substring(0, suffix);
        }
    }

    /** The methods of one kind, one per node of the call graph. */
    public static synchronized List<Method> methods(final Kind kind) {
        return METHODS.values().stream().filter(method -> method.kind() == kind).distinct().toList();
    }

    /** The callers of a method, from the program to the method itself. */
    public static synchronized List<String> path(final String node) {
        final List<String> path = new ArrayList<>(paths.apply(node));
        Collections.reverse(path);
        return path;
    }
}
