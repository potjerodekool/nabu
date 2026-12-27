package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaLangAccessClassTest {

    /** Which anonymous class of System it is depends on the JDK: System$2 with 21, System$1 with 25. */
    @Test
    void theClassOfSystemThatImplementsJavaLangAccess() {
        final Class<?> access = BytecodeReachabilityCompiler.javaLangAccessClass();

        assertTrue(access.getName().startsWith("java.lang.System$"), access.getName());
        assertTrue(Arrays.stream(access.getInterfaces())
                .anyMatch(i -> i.getName().equals("jdk.internal.access.JavaLangAccess")), access.getName());
    }
}
