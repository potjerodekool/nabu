package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every substituted method of the atomic arrays against the same method of the JDK: the same result and the same
 * array afterwards. Whether they hold the monitor is not tested.
 */
class AtomicArraySubstitutionTest {

    @Test
    void integers() throws Exception {
        compare(AtomicIntegerArraySubstitution.class, () -> new int[]{10, 20, 30},
                array -> new AtomicIntegerArray((int[]) array),
                object -> {
                    final var atomic = (AtomicIntegerArray) object;
                    return Arrays.toString(new int[]{atomic.get(0), atomic.get(1), atomic.get(2)});
                }, new Object[]{20, 99, 7}, new Object[]{21, 99, 7});
    }

    @Test
    void longs() throws Exception {
        final long big = 1L << 40;
        compare(AtomicLongArraySubstitution.class, () -> new long[]{big, big + 1, big + 2},
                array -> new AtomicLongArray((long[]) array),
                object -> {
                    final var atomic = (AtomicLongArray) object;
                    return Arrays.toString(new long[]{atomic.get(0), atomic.get(1), atomic.get(2)});
                }, new Object[]{big + 1, big + 9, 7L}, new Object[]{big, big + 9, 7L});
    }

    @Test
    void references() throws Exception {
        final String a = "a";
        final String b = "b";
        compare(AtomicReferenceArraySubstitution.class, () -> new Object[]{a, b, "c"},
                array -> new AtomicReferenceArray<>((Object[]) array),
                object -> {
                    final var atomic = (AtomicReferenceArray<?>) object;
                    return atomic.get(0) + " " + atomic.get(1) + " " + atomic.get(2);
                }, new Object[]{b, "x", "y"}, new Object[]{a, "x", "y"});
    }

    private interface Factory {
        Object create() throws Exception;
    }

    private interface Wrap {
        Object wrap(Object array);
    }

    private interface Contents {
        String of(Object atomic);
    }

    /**
     * @param matching values for a method with values: the first is what is at index 1
     * @param other    the same, with a first value that is not there
     */
    private static void compare(final Class<?> substitution, final Factory array, final Wrap jdk,
                                final Contents contents, final Object[] matching, final Object[] other)
            throws Exception {
        final Constructor<?> constructor = substitution.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Field field = substitution.getDeclaredField("array");
        field.setAccessible(true);
        final var differences = new ArrayList<String>();

        for (final Method method : substitution.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            for (final Object[] values : List.of(matching, other)) {
                final Object substitute = constructor.newInstance();
                final Object own = array.create();
                field.set(substitute, own);
                final Object real = jdk.wrap(array.create());

                final Object[] arguments = new Object[method.getParameterCount()];
                for (int i = 0; i < arguments.length; i++) {
                    // the index, then the values
                    arguments[i] = i == 0 ? 1 : values[arguments.length == 2 ? 1 : i - 1];
                }
                final Method counterpart = real.getClass().getMethod(method.getName(), method.getParameterTypes());
                final Object expected = counterpart.invoke(real, arguments);
                final Object actual = method.invoke(substitute, arguments);
                // the weak ones may fail when they can succeed; the JDK's do not on an array of one thread
                if (!String.valueOf(expected).equals(String.valueOf(actual))
                        || !contents.of(real).equals(contents.of(jdk.wrap(own)))) {
                    differences.add(method.getName() + Arrays.toString(arguments) + ": " + expected + " "
                            + contents.of(real) + " but " + actual + " " + contents.of(jdk.wrap(own)));
                }
            }
        }
        assertEquals(List.of(), differences);
    }
}
