package io.github.potjerodekool.nabu.backend.ir;

/**
 * The method part of a function symbol ({@code Owner_method}). A constructor is {@code Owner_init}, so a method that is
 * itself called {@code init} needs another name: without one a call of an inherited or default {@code init} reaches the
 * constructor. A JVM method name cannot contain a dot, so {@link #INIT_METHOD} clashes with no other method.
 */
public final class MethodSymbols {

    public static final String INIT_METHOD = "init.m";

    private MethodSymbols() {
    }

    /** The name in a symbol of the method with this name; not for {@code <init>}. */
    public static String symbolName(final String methodName) {
        return "init".equals(methodName) ? INIT_METHOD : methodName;
    }

    /** The name of the method of which this is the name in a symbol; not for a constructor. */
    public static String methodName(final String symbolName) {
        return INIT_METHOD.equals(symbolName) ? "init" : symbolName;
    }
}
