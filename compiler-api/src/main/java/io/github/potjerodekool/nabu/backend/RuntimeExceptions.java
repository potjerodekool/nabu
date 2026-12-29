package io.github.potjerodekool.nabu.backend;

import java.util.List;

/**
 * Exception classes that a native backend's C runtime throws itself (a null
 * receiver, a bad index, a failing native call). The runtime creates them as
 * real compiled objects, with their {@code (String)} constructor, so code
 * that catches one can call {@code getMessage()} and the like; the
 * reachability analysis keeps those constructors, and the backend emits a
 * table to find them ({@code nabu_exception_table}).
 */
public final class RuntimeExceptions {

    /** Internal class names. */
    public static final List<String> CLASSES = List.of(
            "java/lang/RuntimeException",
            "java/lang/Exception",
            "java/lang/IllegalStateException",
            "java/lang/NullPointerException",
            "java/lang/ArrayIndexOutOfBoundsException",
            "java/lang/ArithmeticException",
            "java/lang/ClassCastException",
            "java/lang/UnsupportedOperationException",
            "java/lang/IndexOutOfBoundsException",
            "java/lang/IllegalArgumentException",
            "java/lang/ClassNotFoundException",
            "java/lang/InstantiationException",
            "java/lang/NoSuchMethodException",
            "java/lang/NoSuchFieldException",
            "java/lang/NegativeArraySizeException",
            "java/lang/ArrayStoreException",
            "java/lang/NoClassDefFoundError",
            "java/lang/InterruptedException",
            "java/lang/IllegalMonitorStateException",
            "java/lang/IllegalThreadStateException",
            "java/io/IOException",
            "java/io/FileNotFoundException");

    private RuntimeExceptions() {
    }
}
