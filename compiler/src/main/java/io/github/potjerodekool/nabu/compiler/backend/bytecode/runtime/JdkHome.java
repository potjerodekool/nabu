package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

/**
 * The JDK whose classes a native javac compiles against: {@code JAVA_HOME}. The property {@code java.home} of a native
 * executable is its own directory, so javac and the {@code jrt} file system ask here (see the substitutions for javac
 * in {@code BytecodeReachabilityCompiler}). Written for bytecode lowering.
 */
public final class JdkHome {

    private JdkHome() {
    }

    public static String get() {
        final String home = System.getenv("JAVA_HOME");
        if (home == null || home.isEmpty()) {
            return System.getProperty("java.home");
        }
        return home;
    }
}
