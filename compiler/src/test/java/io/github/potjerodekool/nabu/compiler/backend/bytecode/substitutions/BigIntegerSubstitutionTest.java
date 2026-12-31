package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The substituted multiplication and squaring give the product of the JDK. */
class BigIntegerSubstitutionTest {

    @Test
    void theProductOfNumbersOfAnySignAndSize() throws Exception {
        final Method multiply = BigIntegerSubstitution.class.getDeclaredMethod("multiplyToomCook3",
                BigInteger.class, BigInteger.class, boolean.class, int.class);
        multiply.setAccessible(true);
        final Random random = new Random(3);
        for (final int bits : new int[]{1, 64, 1000, 8000}) {
            for (int i = 0; i < 8; i++) {
                BigInteger a = new BigInteger(bits, random);
                BigInteger b = new BigInteger(i % 2 == 0 ? bits : bits / 3 + 1, random);
                a = (i & 2) == 0 ? a : a.negate();
                b = (i & 4) == 0 ? b : b.negate();
                assertEquals(a.multiply(b), multiply.invoke(null, a, b, false, 0), a + " * " + b);
            }
        }
    }

    @Test
    void theSquare() throws Exception {
        final Constructor<BigIntegerSubstitution> constructor = BigIntegerSubstitution.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Method square = BigIntegerSubstitution.class.getDeclaredMethod("squareToomCook3",
                boolean.class, int.class);
        square.setAccessible(true);
        // the substitution is the number zero; its body squares "this"
        assertEquals(BigInteger.ZERO, square.invoke(constructor.newInstance(), false, 0));
    }
}
