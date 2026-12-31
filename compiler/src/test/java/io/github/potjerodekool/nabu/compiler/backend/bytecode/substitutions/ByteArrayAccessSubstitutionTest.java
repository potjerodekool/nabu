package io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** The conversions of the message digests give what a {@code ByteBuffer} gives. */
class ByteArrayAccessSubstitutionTest {

    private static final int[] INTS = new Random(1).ints(32).toArray();
    private static final long[] LONGS = new Random(2).longs(16).toArray();

    /** The values, written from offset 3 in an array of 3 + their size + 3 bytes. */
    private static byte[] bytes(final ByteOrder order, final boolean longs, final int count) {
        final var buffer = ByteBuffer.allocate(count * (longs ? 8 : 4) + 6).order(order);
        buffer.position(3);
        for (int i = 0; i < count; i++) {
            if (longs) {
                buffer.putLong(LONGS[i]);
            } else {
                buffer.putInt(INTS[i]);
            }
        }
        return buffer.array();
    }

    @Test
    void integersToBytesAndBack() {
        for (final ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            final boolean big = order == ByteOrder.BIG_ENDIAN;
            final byte[] expected = bytes(order, false, 4);
            final byte[] actual = new byte[expected.length];
            if (big) {
                ByteArrayAccessSubstitution.i2bBig(INTS, 0, actual, 3, 16);
            } else {
                ByteArrayAccessSubstitution.i2bLittle(INTS, 0, actual, 3, 16);
            }
            assertArrayEquals(expected, actual, order.toString());

            final byte[] one = new byte[10];
            if (big) {
                ByteArrayAccessSubstitution.i2bBig4(INTS[0], one, 3);
            } else {
                ByteArrayAccessSubstitution.i2bLittle4(INTS[0], one, 3);
            }
            assertArrayEquals(bytes(order, false, 1), one, order.toString());
        }

        final int[] out = new int[5];
        ByteArrayAccessSubstitution.b2iBig(bytes(ByteOrder.BIG_ENDIAN, false, 4), 3, out, 1, 16);
        assertArrayEquals(new int[]{0, INTS[0], INTS[1], INTS[2], INTS[3]}, out);

        final int[] block = new int[16];
        ByteArrayAccessSubstitution.b2iBig64(bytes(ByteOrder.BIG_ENDIAN, false, 16), 3, block);
        assertArrayEquals(java.util.Arrays.copyOf(INTS, 16), block);
    }

    @Test
    void longsToBytesAndBack() {
        for (final ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            final boolean big = order == ByteOrder.BIG_ENDIAN;
            final byte[] expected = bytes(order, true, 2);
            final byte[] actual = new byte[expected.length];
            final long[] back = new long[3];
            if (big) {
                ByteArrayAccessSubstitution.l2bBig(LONGS, 0, actual, 3, 16);
                ByteArrayAccessSubstitution.b2lBig(expected, 3, back, 1, 16);
            } else {
                ByteArrayAccessSubstitution.l2bLittle(LONGS, 0, actual, 3, 16);
                ByteArrayAccessSubstitution.b2lLittle(expected, 3, back, 1, 16);
            }
            assertArrayEquals(expected, actual, order.toString());
            assertArrayEquals(new long[]{0, LONGS[0], LONGS[1]}, back, order.toString());
        }

        final long[] block = new long[16];
        ByteArrayAccessSubstitution.b2lBig128(bytes(ByteOrder.BIG_ENDIAN, true, 16), 3, block);
        assertArrayEquals(LONGS, block);
    }

    @Test
    void longsFarIntoAnArray() {
        // an offset larger than the number of bytes: the end of the loop depends on it
        final int offset = 40;
        final long[] values = {LONGS[0], LONGS[1]};
        for (final ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            final var buffer = ByteBuffer.allocate(offset + 16).order(order);
            buffer.position(offset);
            buffer.putLong(values[0]).putLong(values[1]);
            final byte[] actual = new byte[offset + 16];
            final long[] back = new long[2];
            if (order == ByteOrder.BIG_ENDIAN) {
                ByteArrayAccessSubstitution.l2bBig(values, 0, actual, offset, 16);
                ByteArrayAccessSubstitution.b2lBig(buffer.array(), offset, back, 0, 16);
            } else {
                ByteArrayAccessSubstitution.l2bLittle(values, 0, actual, offset, 16);
                ByteArrayAccessSubstitution.b2lLittle(buffer.array(), offset, back, 0, 16);
            }
            assertArrayEquals(buffer.array(), actual, order.toString());
            assertArrayEquals(values, back, order.toString());
        }
    }
}
