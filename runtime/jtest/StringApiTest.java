import java.nio.charset.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/** A broad set of String-using JDK APIs (join, format, parse, charsets, regex, builders, text blocks, concat): the output equals java's. */
public class StringApiTest {
    static int n = 0;
    static void t(String name, Supplier<Object> s) {
        String r;
        try { Object o = s.get(); r = o instanceof Object[] a ? Arrays.deepToString(a) : o instanceof byte[] b ? Arrays.toString(b) : o instanceof char[] c ? new String(c) : String.valueOf(o); }
        catch (Throwable e) { r = "EXC " + e.getClass().getName() + ": " + e.getMessage(); }
        System.out.println(name + " = " + r);
    }
    public static void main(String[] args) throws Exception {
        String a = "héllo wörld €", asc = "hello", e = "";
        t("join", () -> String.join("-", "a", "b", "c"));
        t("joiner", () -> new StringJoiner(", ", "[", "]").add("x").add("é").toString());
        t("repeat", () -> "ab€".repeat(3));
        t("concat", () -> asc.concat(a));
        t("valueOf char[]", () -> String.valueOf(new char[] {'a', 'é', '€'}));
        t("copyValueOf", () -> String.copyValueOf(new char[] {'x', 'y', 'z'}, 1, 2));
        t("Integer.toString", () -> Integer.toString(-123456) + Integer.toHexString(255) + Integer.toBinaryString(5) + Integer.toOctalString(64));
        t("Long.toString", () -> Long.toString(Long.MIN_VALUE) + Long.toHexString(-1L));
        t("Integer.parse", () -> Integer.parseInt("-77") + Integer.valueOf("12") + Long.parseLong("123456789012"));
        t("Double", () -> Double.toString(1.5e300) + Double.parseDouble("2.5e-3") + Float.toString(3.25f));
        t("getBytes utf8", () -> a.getBytes(StandardCharsets.UTF_8));
        t("getBytes latin1", () -> "héllo".getBytes(StandardCharsets.ISO_8859_1));
        t("getBytes utf16", () -> "hé".getBytes(StandardCharsets.UTF_16));
        t("new String bytes", () -> new String(new byte[] {104, (byte) 0xc3, (byte) 0xa9}, StandardCharsets.UTF_8));
        t("new String latin1", () -> new String(new byte[] {104, (byte) 0xe9}, StandardCharsets.ISO_8859_1));
        t("chars", () -> a.chars().sum());
        t("codePoints", () -> "a😀b".codePoints().boxed().collect(Collectors.toList()));
        t("codePointAt", () -> "a😀b".codePointAt(1) + " " + "a😀b".length() + " " + "a😀b".codePointCount(0, 4));
        t("toCharArray", () -> a.toCharArray());
        t("getChars", () -> { char[] c = new char[5]; a.getChars(1, 4, c, 1); return c; });
        t("upper/lower", () -> a.toUpperCase() + a.toLowerCase());
        t("trim strip", () -> "  x é  ".trim() + "|" + "  x é  ".strip() + "|" + "  x".stripLeading() + "|" + "x  ".stripTrailing());
        t("split", () -> a.split(" "));
        t("split regex", () -> "a1b22c333d".split("\\d+"));
        t("replace", () -> a.replace('l', 'L') + a.replace("wör", "WOER") + a.replaceAll("[aeiou]", "_"));
        t("indexOf", () -> a.indexOf('€') + " " + a.indexOf("wör") + " " + a.lastIndexOf('l'));
        t("substring", () -> a.substring(1, 5) + a.substring(7));
        t("compare", () -> "abc".compareTo("abd") + " " + "Abc".compareToIgnoreCase("abC") + " " + "é".compareTo("e"));
        t("equalsIgnoreCase", () -> "héllo".equalsIgnoreCase("HÉLLO"));
        t("contentEquals", () -> asc.contentEquals(new StringBuilder("hello")));
        t("regionMatches", () -> a.regionMatches(true, 1, "HÉL", 0, 3));
        t("hashCode", () -> a.hashCode() + " " + asc.hashCode() + " " + e.hashCode());
        t("intern", () -> new String("zz").intern() == "zz");
        t("format", () -> String.format("%5d|%-6s|%08.3f|%x|%c|%b|%,d|%e", 42, "é", 3.14159, 255, 'é', true, 1234567, 12345.678));
        t("formatted", () -> "%s=%d".formatted("k", 5));
        t("valueOf misc", () -> String.valueOf(1.0f) + String.valueOf(true) + String.valueOf((Object) null) + String.valueOf('c') + String.valueOf(12L));
        t("StringBuilder", () -> new StringBuilder("héllo").reverse().insert(2, "€").append(1.5).append('x').append(new char[] {'q'}).toString());
        t("StringBuilder ops", () -> { StringBuilder b = new StringBuilder("abcdef"); b.delete(1, 3).replace(0, 1, "ZZ").setCharAt(1, 'é'); return b + " " + b.indexOf("d") + " " + b.length(); });
        t("StringBuffer", () -> new StringBuffer("ab").append(3).insert(0, "é").toString());
        t("lines", () -> "a\nb\r\nc".lines().collect(Collectors.toList()));
        t("indent", () -> "a\nb".indent(2));
        t("stripIndent", () -> "   a\n    b".stripIndent());
        t("translateEscapes", () -> "a\\tb\\n".translateEscapes());
        t("isBlank", () -> "  ".isBlank() + " " + e.isEmpty());
        t("transform", () -> "x".transform(s -> s + "y"));
        t("chars filter", () -> a.chars().filter(Character::isLetter).count());
        t("Character", () -> Character.toString('é') + Character.toString(128512) + Character.getNumericValue('7') + Character.toChars(65)[0]);
        t("Base64", () -> Base64.getEncoder().encodeToString(a.getBytes(StandardCharsets.UTF_8)) + " " + new String(Base64.getDecoder().decode("aMOpbGxv"), StandardCharsets.UTF_8));
        t("HexFormat", () -> HexFormat.of().formatHex(new byte[] {1, (byte) 0xab}) + " " + Arrays.toString(HexFormat.of().parseHex("01ab")));
        t("UUID", () -> UUID.fromString("123e4567-e89b-12d3-a456-426614174000").toString() + " " + new UUID(1, 2));
        t("URLEncoder", () -> java.net.URLEncoder.encode("a b&é=€", StandardCharsets.UTF_8) + " " + java.net.URLDecoder.decode("a+b%26%C3%A9", StandardCharsets.UTF_8));
        t("String.valueOf(char[],..)", () -> String.valueOf(new char[] {'a', 'b', 'c'}, 1, 2));
        t("text block", () -> """
            line1
              line2 €
            """);
        t("concat many", () -> { String s = "a"; int i = 5; long l = 6L; double d = 7.5; char c = 'é'; boolean b = true; Object o = null; return s + i + l + d + c + b + o + 'z' + 1.5f; });
        t("concat const", () -> "x" + 1 + 'c' + 2.0 + "é");
        t("switch string", () -> { String k = "é"; return switch (k) { case "a" -> 1; case "é" -> 2; default -> 3; }; });
        t("Objects", () -> Objects.toString(null, "dflt") + Objects.requireNonNullElse(null, "e") + Objects.hash("a", 1));
        t("Optional", () -> Optional.of("é").map(String::toUpperCase).orElse("-"));
        t("Collectors.joining", () -> Stream.of("a", "é", "c").collect(Collectors.joining("|", "<", ">")));
        t("sorted strings", () -> Stream.of("b", "é", "a", "z", "E").sorted().collect(Collectors.toList()));
        t("TreeMap", () -> new TreeMap<>(Map.of("b", 1, "a", 2, "é", 3)).toString());
        t("Collator-free compare", () -> "apple".compareTo("Apple") + " " + String.CASE_INSENSITIVE_ORDER.compare("a", "B"));
        t("MessageFormat", () -> java.text.MessageFormat.format("{0} has {1} items {2}", "é", 3, 1.5));
        t("String.valueOf(double)", () -> String.valueOf(0.1 + 0.2) + " " + (float) 1e10 + " " + 100.0 + " " + 1e-5);
        t("BigDecimal", () -> new java.math.BigDecimal("123.4500").stripTrailingZeros().toPlainString() + " " + new java.math.BigInteger("123456789012345678901234567890").pow(2));
        t("Scanner", () -> { Scanner sc = new Scanner("12 abc é 3.5"); return sc.nextInt() + sc.next() + sc.next() + sc.nextDouble(); });
        t("Properties", () -> { Properties p = new Properties(); try { p.load(new java.io.StringReader("a=1\nb=é\\u20ac\n")); } catch (Exception x) { throw new RuntimeException(x); } return new TreeMap<>(p); });
        t("StringReader", () -> { try { return new java.io.BufferedReader(new java.io.StringReader("l1\nl2")).lines().collect(Collectors.toList()); } catch (Exception x) { throw new RuntimeException(x); } });
        t("ByteArrayOutputStream", () -> { var o = new java.io.ByteArrayOutputStream(); try { o.write("hé".getBytes(StandardCharsets.UTF_8)); } catch (Exception x) {} return o.toString(StandardCharsets.UTF_8) + o.size(); });
        t("String.valueOf obj", () -> String.valueOf(List.of(1, 2)) + Map.of("k", "v") + Optional.empty());
        t("Arrays.toString", () -> Arrays.toString(new String[] {"a", null, "é"}) + Arrays.asList("x", "y"));
        t("char math", () -> (char) ('a' + 1) + "" + (int) 'é' + (char) 233);
        t("StringBuilder big", () -> { StringBuilder b = new StringBuilder(); for (int i = 0; i < 2000; i++) b.append(i % 10); return b.length() + b.substring(1995); });
        t("chars of non-ascii", () -> { int s = 0; for (char c : "é€😀".toCharArray()) s += c; return s; });
        t("Integer cache toString", () -> Integer.valueOf(127).toString() + Integer.toString(255, 16) + Integer.parseInt("ff", 16));
        t("parse errors", () -> { try { Integer.parseInt("x1"); } catch (NumberFormatException x) { return x.getMessage(); } return "none"; });
        t("exception message", () -> { try { "abc".substring(5); } catch (Exception x) { return x.getMessage(); } return "none"; });
        t("String.format %s obj", () -> String.format("%s %S %10.4s|", List.of(1), "é", "abcdefgh"));
    }
}
