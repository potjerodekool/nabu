package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

/**
 * Stack traces in a native executable. {@code Throwable.fillInStackTrace}
 * (see {@code ThrowableSubstitution}) stores the return addresses of the
 * running frames as a {@code long[]}; they are turned into
 * {@link StackTraceElement}s only when someone asks for the trace. The C
 * runtime finds the function of an address in the symbol table of the
 * executable. Functions that come from source also have a line table (see
 * {@code DebugLines}), which gives the file and line; functions compiled from
 * bytecode have none. The functions that LLVM inlined into another one are frames
 * of their own when they come from source (the debug info of the backend names
 * them, with the line of the call); an inlined function compiled from bytecode
 * is missing. Written for bytecode lowering: no string concatenation with
 * {@code +} and no lambdas.
 */
public final class StackTraceSupport {

    /** The most frames a trace holds. */
    private static final int MAX_FRAMES = 128;

    /** The symbol prefix of this class: its own frames are not part of a trace. */
    private static final String SUPPORT_PREFIX = "io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime.StackTraceSupport_";

    private StackTraceSupport() {
    }

    /** The return addresses of the calling frames, innermost first, or null when they cannot be walked. */
    private static native long[] capture0(int max);

    /** "package.Owner_member" of the function that contains the address, or null when unknown. */
    private static native String frameName0(long address);

    /**
     * "symbol, file and line" separated by tabs of the source line at the address, or null.
     * The symbol is the function the line belongs to: another one than
     * {@link #frameName0} gives when that function was inlined.
     */
    private static native String frameLocation0(long address);

    /**
     * The callers of the function at the address when it was inlined, innermost first, one line each:
     * "symbol, file and line" separated by tabs. The line is that of the call in the caller; the last caller is the
     * function around the address. Null when nothing was inlined there.
     */
    private static native String frameInlines0(long address);

    public static long[] capture() {
        return capture0(MAX_FRAMES);
    }

    public static StackTraceElement[] elements(final Object backtrace) {
        if (backtrace == null) {
            return new StackTraceElement[0];
        }
        final long[] addresses = (long[]) backtrace;
        final StackTraceElement[] found = new StackTraceElement[addresses.length * 16];
        int count = 0;
        boolean leading = true;
        for (final long address : addresses) {
            final String name = frameName0(address);
            if (name == null) {
                continue;
            }
            // The program starts in the C function main; what is below it
            // (mainCRTStartup, ...) is not part of a trace.
            if ("main".equals(name)) {
                break;
            }
            String file = null;
            int line = -1;
            String scope = name;
            final String location = frameLocation0(address);
            if (location != null) {
                final int firstTab = location.indexOf('\t');
                final int lastTab = location.lastIndexOf('\t');
                scope = location.substring(0, firstTab);
                file = location.substring(firstTab + 1, lastTab);
                line = number(location, lastTab + 1);
            }
            final String inlines = frameInlines0(address);
            if (inlines != null) {
                // The innermost inlined function, then each function it was inlined into, up to the one around the address.
                int from = 0;
                while (from < inlines.length() && count < found.length) {
                    final int end = inlines.indexOf('\n', from);
                    final int tab1 = inlines.indexOf('\t', from);
                    final int tab2 = inlines.indexOf('\t', tab1 + 1);
                    final String callerFile = tab2 > tab1 + 1 ? inlines.substring(tab1 + 1, tab2) : null;
                    final StackTraceElement frame = element(inlines.substring(from, tab1), callerFile,
                            number(inlines.substring(tab2 + 1, end), 0), leading);
                    if (frame != null) {
                        found[count++] = frame;
                        leading = false;
                    }
                    from = end + 1;
                }
                continue;
            }
            // A line of an inlined function belongs to that function; the
            // symbol around the address is its caller, whose own line is lost.
            if (!scope.equals(name)) {
                final StackTraceElement inner = element(scope, file, line, leading);
                if (inner != null) {
                    found[count++] = inner;
                    leading = false;
                }
                file = null;
                line = -1;
            }
            final StackTraceElement frame = element(name, file, line, leading);
            if (frame != null) {
                found[count++] = frame;
                leading = false;
            }
        }
        final StackTraceElement[] result = new StackTraceElement[count];
        System.arraycopy(found, 0, result, 0, count);
        return result;
    }

    /**
     * The decimal number in {@code text} from {@code start}, or -1. Not Integer.parseInt: its error path formats a
     * message (String.format), which would put the whole Formatter, locale and time machinery in every program that
     * can print a stack trace.
     */
    private static int number(final String text, final int start) {
        int value = 0;
        if (start >= text.length()) {
            return -1;
        }
        for (int i = start; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    /** The element for a symbol "package.Owner_member", or null for a frame that is not part of the trace. */
    private static StackTraceElement element(final String name, final String file, final int line,
                                             final boolean leading) {
        // An overload index "$_25" at the end belongs to the method name (not a second "_" separator).
        String symbol = name;
        int digits = symbol.length();
        while (digits > 0 && symbol.charAt(digits - 1) >= '0' && symbol.charAt(digits - 1) <= '9') {
            digits--;
        }
        if (digits < symbol.length() && digits >= 2 && symbol.charAt(digits - 1) == '_' && symbol.charAt(digits - 2) == '$') {
            symbol = symbol.substring(0, digits - 2);
        }
        final int split = symbol.lastIndexOf('_');
        if (split <= 0) {
            return null;
        }
        // The functions of the runtime that make the exception (nabu_new.exception, jcl_throw.new) are no part of a trace.
        final String owner = symbol.substring(0, split);
        if ("nabu".equals(owner) || "jcl".equals(owner) || owner.startsWith("nabu_") || owner.startsWith("jcl_")) {
            return null;
        }
        String method = symbol.substring(split + 1);
        final int overload = method.indexOf('$');
        if (overload > 0) {
            method = method.substring(0, overload);
        }
        if ("init".equals(method)) {
            method = "<init>";
        } else if ("init.m".equals(method)) {
            // A method that is itself called init (MethodSymbols.INIT_METHOD).
            method = "init";
        } else if ("clinit".equals(method)) {
            method = "<clinit>";
        }
        // The frames that create the exception are not part of its trace.
        if (leading && ("<init>".equals(method) || "fillInStackTrace".equals(method)
                || symbol.startsWith(SUPPORT_PREFIX))) {
            return null;
        }
        return new StackTraceElement(symbol.substring(0, split), method, file, line);
    }
}
