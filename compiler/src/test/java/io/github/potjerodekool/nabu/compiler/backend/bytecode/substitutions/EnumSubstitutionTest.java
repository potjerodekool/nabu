package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The substituted {@code Enum.valueOf}, against what the JDK's own does. */
class EnumSubstitutionTest {

    private enum Color {
        RED;

        @Override
        public String toString() {
            return "red";
        }
    }

    @Test
    void aConstantIsFoundByItsNameAndNotByItsText() {
        assertEquals(Color.RED, EnumSubstitution.valueOf(Color.class, "RED"));
        final var thrown = assertThrows(IllegalArgumentException.class,
                () -> EnumSubstitution.valueOf(Color.class, "red"));
        assertEquals(message(() -> Enum.valueOf(Color.class, "red")), thrown.getMessage());
    }

    @Test
    void aNameOfNullIsRefused() {
        final var thrown = assertThrows(NullPointerException.class,
                () -> EnumSubstitution.valueOf(Color.class, null));
        assertEquals("Name is null", thrown.getMessage());
    }

    private static String message(final Runnable runnable) {
        return assertThrows(IllegalArgumentException.class, runnable::run).getMessage();
    }
}
