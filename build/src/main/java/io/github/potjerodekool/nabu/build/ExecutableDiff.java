package io.github.potjerodekool.nabu.build;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Says where two executables differ: per section for PE (Windows) and 64-bit ELF (Linux), by offset for anything else. It is a help for finding the cause, not a
 * verdict: the verdict is that the bytes are equal.
 */
final class ExecutableDiff {

    private ExecutableDiff() {
    }

    /** The differences, none when the bytes are equal. */
    static List<String> compare(final byte[] first, final byte[] second) {
        if (Arrays.equals(first, second)) {
            return List.of();
        }
        final var differences = new ArrayList<String>();
        if (first.length != second.length) {
            differences.add("size: " + first.length + " and " + second.length + " bytes");
        }
        differences.add("first difference at offset " + Arrays.mismatch(first, second));
        final var a = sections(first);
        final var b = sections(second);
        if (a == null || b == null) {
            return differences;
        }
        boolean inSection = false;
        for (final var entry : a.entrySet()) {
            final var other = b.get(entry.getKey());
            if (other == null) {
                differences.add("section " + entry.getKey() + ": only in the first");
                inSection = true;
            } else if (!Arrays.equals(entry.getValue(), other)) {
                differences.add("section " + entry.getKey() + ": differs (" + count(entry.getValue(), other) + " bytes)");
                inSection = true;
            }
        }
        for (final var name : b.keySet()) {
            if (!a.containsKey(name)) {
                differences.add("section " + name + ": only in the second");
                inSection = true;
            }
        }
        if (!inSection) {
            differences.add("no section differs: the headers do (a time stamp or a build id)");
        }
        return differences;
    }

    private static int count(final byte[] a, final byte[] b) {
        int differ = Math.abs(a.length - b.length);
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            if (a[i] != b[i]) {
                differ++;
            }
        }
        return differ;
    }

    /** Name to content of the sections that are in the file, or null when the format is not known or the file does not hold what its headers say. */
    private static Map<String, byte[]> sections(final byte[] data) {
        try {
            final var b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            if (data.length > 64 && data[0] == 'M' && data[1] == 'Z') {
                return pe(data, b);
            }
            if (data.length > 64 && data[0] == 0x7f && data[1] == 'E' && data[2] == 'L' && data[3] == 'F' && data[4] == 2 && data[5] == 1) {
                return elf(data, b);
            }
            return null;
        } catch (final IndexOutOfBoundsException | IllegalArgumentException | NegativeArraySizeException e) {
            return null;
        }
    }

    private static Map<String, byte[]> pe(final byte[] data, final ByteBuffer b) {
        final int header = b.getInt(0x3c);
        if (b.getInt(header) != 0x00004550) {
            return null;
        }
        final int count = Short.toUnsignedInt(b.getShort(header + 6));
        final int table = header + 24 + Short.toUnsignedInt(b.getShort(header + 20));
        final var sections = new LinkedHashMap<String, byte[]>();
        for (int i = 0; i < count; i++) {
            final int entry = table + 40 * i;
            final int size = b.getInt(entry + 16);
            final int offset = b.getInt(entry + 20);
            put(sections, name(data, entry, 8), Arrays.copyOfRange(data, offset, offset + size));
        }
        return sections;
    }

    private static Map<String, byte[]> elf(final byte[] data, final ByteBuffer b) {
        final int table = Math.toIntExact(b.getLong(0x28));
        final int entrySize = Short.toUnsignedInt(b.getShort(0x3a));
        final int count = Short.toUnsignedInt(b.getShort(0x3c));
        final int names = Math.toIntExact(b.getLong(table + entrySize * Short.toUnsignedInt(b.getShort(0x3e)) + 24));
        final var sections = new LinkedHashMap<String, byte[]>();
        for (int i = 0; i < count; i++) {
            final int entry = table + entrySize * i;
            final int type = b.getInt(entry + 4);
            if (type == 0 || type == 8) {   // none, or no bytes in the file (.bss)
                continue;
            }
            final int offset = Math.toIntExact(b.getLong(entry + 24));
            final int size = Math.toIntExact(b.getLong(entry + 32));
            put(sections, name(data, names + b.getInt(entry), 256), Arrays.copyOfRange(data, offset, offset + size));
        }
        return sections;
    }

    private static void put(final Map<String, byte[]> sections, final String name, final byte[] content) {
        var key = name;
        for (int i = 2; sections.containsKey(key); i++) {
            key = name + " #" + i;
        }
        sections.put(key, content);
    }

    private static String name(final byte[] data, final int from, final int max) {
        int end = from;
        while (end < from + max && end < data.length && data[end] != 0) {
            end++;
        }
        return new String(data, from, end - from, StandardCharsets.US_ASCII);
    }
}
