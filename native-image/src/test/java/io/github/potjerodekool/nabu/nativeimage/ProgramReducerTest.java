package io.github.potjerodekool.nabu.nativeimage;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgramReducerTest {

    private static final String SOURCE = """
            class A {
                static int unused = 1;

                static void run() {
                    int x = 1;
                    int y = 2;
                    for (int i = 0; i < 3; i++) {
                        if (y > 0) {
                            y++;
                        } else {
                            x = bad("}{");
                        }
                    }
                    y = 3;
                }
            }
            """;

    @Test
    void keepsOnlyWhatTheFailureNeeds() {
        // stands for compiling: the class, the method, and the declaration of what is written
        final Predicate<String> compiles = s -> s.startsWith("class A {") && s.contains("static void run() {")
                && (!s.contains("x = bad(") || s.contains("int x = 1;"));

        assertEquals("""
                class A {
                    static void run() {
                        int x = 1;
                                x = bad("}{");
                    }
                }
                """, reduce(compiles, s -> s.contains("bad("), 3));
    }

    @Test
    void keepsEverythingWhenNothingCanBeLeftOut() {
        final String all = SOURCE.replace("\n\n", "\n");

        assertEquals(all, reduce(s -> true, all::equals, 3));
    }

    private static String reduce(final Predicate<String> compiles, final Predicate<String> fails, final int batch) {
        return ProgramReducer.reduce(SOURCE, compiles, sources -> {
            assertTrue(sources.size() <= batch);
            final List<Boolean> result = sources.stream().map(fails::test).toList();
            return result;
        }, batch, 60_000);
    }
}
