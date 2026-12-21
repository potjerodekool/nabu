import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * A String of the interpreter is a UTF-8 C string, not the byte array of the JDK: what the JDK reads from that array (the encodings,
 * the hash, the builders) is done by natives. The output is compared with that of java.
 */
public class StringBytesTest {
    static void t(String name, Supplier<Object> s) {
        try {
            Object o = s.get();
            String text = o instanceof Object[] ? Arrays.toString((Object[]) o) : o instanceof char[] ? new String((char[]) o) : o instanceof byte[] ? Arrays.toString((byte[]) o) : String.valueOf(o);
            System.out.println(name + " = " + text.replace('\0', '_'));
        } catch (Throwable e) {
            System.out.println(name + " ! " + e.getClass().getName() + ": " + e.getMessage());
        }
    }

    static final String S = "h\u00e9llo w\u00f6rld \u65e5\u672c \ud83d\ude00 end";

    static StringBuilder sb() { return new StringBuilder(S); }

    public static void main(String[] args) throws Exception {
        // arrays that the natives make are arrays of their class
        t("splitObject", () -> { Object o = "a,b,,c".split(","); return (o instanceof Object[]) + " " + (o instanceof String[]) + " " + ((String[]) o).length; });
        t("splitDigits", () -> Arrays.toString("a1b22c".split("\\d")) + Arrays.toString("a b".split("\\s")) + Arrays.toString("a.b".split("\\.")));
        // the text of a builder as a stream
        t("sbChars", () -> new StringBuilder("abc").chars().sum() + " " + sb().chars().sum() + " " + sb().codePoints().count() + " " + new StringBuffer("xy").chars().count());
        t("sbInsertChars", () -> new StringBuilder("ab").insert(1, new char[] {'x', 'y'}) + " " + new StringBuilder("ab").insert(1, new char[] {'x', 'y', 'z'}, 1, 2)
                + " " + new StringBuilder("ab").insert(1, (CharSequence) "xyz", 1, 3) + " " + sb().insert(2, new char[] {'\u00e9', '\u65e5'}));
        t("sbCodePoints", () -> sb().codePointCount(0, 21) + " " + sb().codePointCount(14, 18) + " " + sb().codePointBefore(18) + " " + sb().offsetByCodePoints(0, 5) + " " + sb().codePointAt(17));
        t("sbSetLength", () -> { StringBuilder b = new StringBuilder("hello"); b.setLength(8); String a = b.toString(); b.setLength(2); return a.length() + " " + (int) a.charAt(6) + " " + b + " " + b.length(); });
        t("sbCompare", () -> sb().compareTo(new StringBuilder("h\u00e9llp")) + " " + new StringBuilder("\u00e9").compareTo(new StringBuilder("f")) + " " + sb().compareTo(sb()));
        t("sbAppendRange", () -> new StringBuilder("x").append(S, 1, 8).append((CharSequence) sb(), 12, 15).append(new char[] {'\u00e9', 'x', '\u65e5'}, 1, 2));
        t("sbAppendRangeErr", () -> new StringBuilder("x").append(S, 5, 2));
        // the encodings
        t("utf8Nul", () -> Arrays.toString("a\0b".getBytes(StandardCharsets.UTF_8)) + " " + "a\0b".length() + " " + new String(new byte[] {97, 0, 98}, StandardCharsets.UTF_8).length());
        t("utf8Lone", () -> Arrays.toString(new String(new char[] {'a', 0xD83D, 'b'}).getBytes(StandardCharsets.UTF_8)) + Arrays.toString(new String(new char[] {0xDE00}).getBytes(StandardCharsets.ISO_8859_1)));
        t("utf16Lone", () -> Arrays.toString(new String(new char[] {0xD83D, 'a'}).getBytes(StandardCharsets.UTF_16LE)) + Arrays.toString(new String(new char[] {0xD83D, 0xDE00}).getBytes(StandardCharsets.UTF_16BE)));
        t("utf8Malformed", () -> new String(new byte[] {104, (byte) 0xe2, (byte) 0x82, 105, (byte) 0xc0, (byte) 0xaf, (byte) 0xf0, (byte) 0x9f, (byte) 0x98}, StandardCharsets.UTF_8).chars().boxed().collect(Collectors.toList()));
        t("asciiMalformed", () -> new String(new byte[] {97, (byte) 0xe9, 98}, StandardCharsets.US_ASCII).chars().boxed().collect(Collectors.toList()));
        t("cp1252", () -> Arrays.toString("\u00e9\u20ac\u2019x".getBytes(Charset.forName("windows-1252"))) + " " + new String(new byte[] {(byte) 0xe9, (byte) 0x80, (byte) 0x92, 120}, Charset.forName("windows-1252")).chars().boxed().collect(Collectors.toList()));
        t("fileMalformed", () -> {
            try {
                Path p = Files.createTempFile("sbt", ".txt");
                Files.write(p, new byte[] {104, (byte) 0xff, 105});
                try { return Files.readString(p); } catch (MalformedInputException e) { return "MalformedInputException"; } finally { Files.delete(p); }
            } catch (IOException e) { return e.toString(); }
        });
        // the hash of a String is over its UTF-16 units: the order of a HashMap depends on it
        t("hash", () -> "\u00e9".hashCode() + " " + "\ud83d\ude00".hashCode() + " " + Objects.hash("\u00e9", 1) + " " + List.of("\u00e9", "\u00fc").hashCode() + " " + Arrays.hashCode(new String[] {"\u65e5"}));
        t("hashMapOrder", () -> { Map<String, Integer> m = new HashMap<>(); for (String k : new String[] {"\u00e9", "\u00fc", "\u00df", "\u65e5\u672c", "\ud83d\ude00", "abc", "Zo\u00eb", "na\u00efve", "x"}) m.put(k, k.length()); return m; });
        t("hashSetOrder", () -> new HashSet<>(List.of("\u00e9", "\u00fc", "\u00df", "\u65e5\u672c", "\ud83d\ude00", "abc", "Zo\u00eb")).toString());
        // numbers, formats and trim
        t("radix", () -> Integer.toString(-35, 36) + " " + Integer.toString(-255, 16) + " " + Integer.toString(255, 2) + " " + Integer.toString(Integer.MIN_VALUE, 16) + " " + Long.toString(-35L, 36));
        t("formatUpper", () -> String.format("%S|%S|%10S", "stra\u00dfe", "\u00e9\u00fc", "\u00df"));
        t("trimNul", () -> "\0 a \0".trim().length() + " " + "\u0001a\u001f".trim() + " " + "  \0".trim().isEmpty());
    }
}
