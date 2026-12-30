package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChunkedCodegenTest {

    private static final long GB = 1L << 30;

    @Test
    void optimizingThreadsFollowTheProcessorsAndTheMemory() {
        assertEquals(12, ChunkedCodegen.optimizingThreads(16, 32 * GB));
        assertEquals(12, ChunkedCodegen.optimizingThreads(64, 256 * GB));
        assertEquals(3, ChunkedCodegen.optimizingThreads(4, 32 * GB));
        assertEquals(6, ChunkedCodegen.optimizingThreads(16, 16 * GB));
        assertEquals(1, ChunkedCodegen.optimizingThreads(1, 2 * GB));
        // memory that cannot be read: a careful number
        assertEquals(4, ChunkedCodegen.optimizingThreads(16, 0));
    }
}
