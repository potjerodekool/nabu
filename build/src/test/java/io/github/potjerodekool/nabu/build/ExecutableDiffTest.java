package io.github.potjerodekool.nabu.build;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutableDiffTest {

    /** A small PE file with a .text and a .data section of 16 bytes. */
    private static byte[] pe(final int stamp, final int text, final int data) {
        final var b = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN);
        b.put(0, (byte) 'M').put(1, (byte) 'Z').putInt(0x3c, 0x40);
        b.putInt(0x40, 0x00004550).putShort(0x46, (short) 2).putInt(0x48, stamp).putShort(0x54, (short) 0);
        section(b, 0x58, ".text", 0x100, text);
        section(b, 0x80, ".data", 0x120, data);
        return b.array();
    }

    /** A small 64-bit ELF file with a section .text of 16 bytes. */
    private static byte[] elf(final int text) {
        final var b = ByteBuffer.allocate(0x200).order(ByteOrder.LITTLE_ENDIAN);
        b.put(0, new byte[]{0x7f, 'E', 'L', 'F', 2, 1});
        b.putLong(0x28, 0x100).putShort(0x3a, (short) 64).putShort(0x3c, (short) 3).putShort(0x3e, (short) 2);
        b.put(0x80, "\0.text\0.shstrtab\0".getBytes(StandardCharsets.US_ASCII));
        b.putInt(0x140, 1).putInt(0x144, 1).putLong(0x158, 0x60).putLong(0x160, 16);
        b.putInt(0x180, 7).putInt(0x184, 3).putLong(0x198, 0x80).putLong(0x1a0, 17);
        b.putInt(0x60, text);
        return b.array();
    }

    private static void section(final ByteBuffer b, final int entry, final String name, final int offset, final int first) {
        b.put(entry, name.getBytes(StandardCharsets.US_ASCII)).putInt(entry + 16, 16).putInt(entry + 20, offset);
        b.putInt(offset, first);
    }

    @Test
    void equalBytesHaveNoDifference() {
        assertEquals(List.of(), ExecutableDiff.compare(pe(1, 2, 3), pe(1, 2, 3)));
    }

    @Test
    void aDifferenceIsReportedPerSection() {
        final var differences = ExecutableDiff.compare(pe(1, 2, 3), pe(1, 2, 4));
        assertTrue(differences.contains("section .data: differs (1 bytes)"), differences.toString());
        assertEquals(List.of("first difference at offset 256", "section .text: differs (1 bytes)"), ExecutableDiff.compare(pe(1, 2, 3), pe(1, 3, 3)));
        assertEquals(List.of("first difference at offset 96", "section .text: differs (1 bytes)"), ExecutableDiff.compare(elf(1), elf(2)));
    }

    @Test
    void aTimeStampInTheHeaderIsSaidToBeOutsideTheSections() {
        assertEquals(List.of("first difference at offset 72", "no section differs: the headers do (a time stamp or a build id)"),
                ExecutableDiff.compare(pe(1, 2, 3), pe(2, 2, 3)));
    }

    @Test
    void otherFilesAndBrokenHeadersAreComparedByOffsetOnly() {
        assertEquals(List.of("size: 3 and 4 bytes", "first difference at offset 3"), ExecutableDiff.compare(new byte[]{1, 2, 3}, new byte[]{1, 2, 3, 4}));
        final var broken = pe(1, 2, 3);
        broken[0x3c] = (byte) 0xff;
        broken[0x3d] = (byte) 0xff;
        assertEquals(1, ExecutableDiff.compare(broken, pe(1, 2, 3)).size());
    }
}
