import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Non-ASCII text: a String is UTF-8 inside the interpreter, Java sees UTF-16 (length, indexes, chars, bytes, case, StringBuilder). */
public class Utf8Test {
    static String sw(String s) { switch (s) { case "caf\u00e9": return "cafe-acute"; case "\u00fcber": return "uber"; default: return "other"; } }
    static void part1() throws Exception {
        String s = "h\u00e9llo w\u00f6rld \u20ac \u4e2d";
        System.out.println(s + " " + s.length());
        System.out.println(s.charAt(1) + " " + (int) s.charAt(1) + " " + (int) s.charAt(s.length() - 1));
        System.out.println(s.substring(1, 4) + "|" + s.substring(12) + "|" + s.indexOf("\u00f6") + " " + s.indexOf('\u20ac') + " " + s.lastIndexOf('l'));
        System.out.println(s.toUpperCase() + " " + s.toLowerCase());
        char[] cs = s.toCharArray(); System.out.println(cs.length + " " + (int) cs[1] + " " + new String(cs, 1, 3) + " " + new String(cs).equals(s));
        System.out.println(s.getBytes("UTF-8").length + " " + new String(s.getBytes("UTF-8"), "UTF-8").equals(s) + " " + s.codePointAt(1) + " " + s.codePointCount(0, s.length()));
        StringBuilder sb = new StringBuilder(); sb.append('\u00e9').append("\u20ac").append((char) 0x4e2d); System.out.println(sb + " " + sb.length() + " " + sb.charAt(1) + " " + sb.reverse());
        System.out.println("\u00e9".equals("\u00e9") + " " + "\u00e9".hashCode() + " " + "\u00e9\u00e8".compareTo("\u00e9a") + " " + "a\u00e9".contains("\u00e9") + " " + s.replace('\u00e9', 'e') + " " + s.replace("\u00f6", "oe"));
        System.out.println(String.valueOf((char) 233) + (char) 233 + " " + "x".repeat(2) + "\u00e9".repeat(2) + " " + String.join(",", "\u00e9", "\u00f6") + " " + Arrays.toString("a\u00e9b".split("\u00e9")));
        System.out.println(String.format("%s|%5s|%-5s|", "\u00e9", "\u00e9", "\u00e9") + " " + "\u1f600".length() + " " + "\u1f600".codePointAt(0) + " " + new StringBuilder().appendCodePoint(0x1F600).length());
        System.out.println("  \u00e9 ".trim() + "|" + "\u00e9".isEmpty() + " " + "\u00c9".equalsIgnoreCase("\u00e9") + " " + Character.isLetter('\u00e9') + " " + Character.toUpperCase('\u00e9') + " " + "caf\u00e9".chars().sum());
        }
    static void part2() throws Exception {
        System.out.println("\u1f600 smile " + "\u1f600".length() + " " + new StringBuilder("a\u1f600b").reverse() + " " + new StringBuilder("a\u1f600b").length());
        System.out.println(sw("caf\u00e9") + sw("\u00fcber") + sw("x") + " " + "\u03a3\u03b1\u03c3 \u0416\u0438\u0432".toUpperCase() + " " + "\u03a3\u0416".toLowerCase());
        Matcher m = Pattern.compile("(\\w+)@(\\w+)").matcher("x \u00e9a@b\u00fc y"); System.out.println(m.find() + " " + m.group(1) + " " + m.start());
        System.out.println("a\u00e9,b\u00fc,c".split(",").length + " " + Arrays.toString("a\u00e9 b\u00fc".split(" ")) + " " + "\u00e9\u00e9".replace("\u00e9", "ee") + " " + "\u00e9".concat("\u00e8") + " " + "x\u00e9y".indexOf('y') + " " + "\u00e9\u00e9".indexOf("\u00e9", 1));
        System.out.println(Arrays.toString("caf\u00e9".getBytes(StandardCharsets.ISO_8859_1)) + " " + new String(new byte[]{99, (byte) 0xe9}, StandardCharsets.ISO_8859_1) + " " + Arrays.toString("\u00e9".getBytes(StandardCharsets.UTF_8)) + " " + new String(new byte[]{(byte) 0xc3, (byte) 0xa9}, StandardCharsets.UTF_8));
        List<String> l = new ArrayList<>(List.of("\u00e9clair", "zebra", "apple", "\u00e0 la", "Zoo")); Collections.sort(l); System.out.println(l);
        Map<String, Integer> mp = new HashMap<>(); mp.put("\u00e9", 1); mp.put("e", 2); System.out.println(mp.get("\u00e9") + " " + mp.get("e") + " " + mp.containsKey("\u00e8"));
        StringBuilder sb = new StringBuilder("h\u00e9llo"); sb.insert(2, "\u20ac").deleteCharAt(0).setCharAt(0, '\u00f6'); sb.append('\u00fc').replace(1, 3, "XY").delete(0, 1);
        System.out.println(sb + " " + sb.length() + " " + sb.indexOf("o") + " " + sb.substring(1, 3));
        System.out.println("\u00e9a".startsWith("\u00e9") + " " + "a\u00e9".endsWith("\u00e9") + " " + "a\u00e9".substring(1).equals("\u00e9") + " " + "\u00e9".compareToIgnoreCase("\u00c9") + " " + "stra\u00dfe".toUpperCase() + " " + "\u00e9".repeat(3).length() + " " + String.valueOf(new char[]{'\u00e9', 'x'}) + " " + Character.toString('\u00e9') + Character.toString(0x1F600) + " " + (char) ('\u00e9' + 1) + " " + (int) Character.toLowerCase('\u00c9'));
        String t = "  \u00e9  "; System.out.println("[" + t.strip() + "][" + t.trim() + "] " + t.isBlank() + " " + "\u00e9".chars().boxed().toList() + " " + "x\u00e9".codePoints().sum() + " " + "\u00e9\n\u00e8".lines().count());
        System.out.println(String.format("%s|%3s|%.1s|%c", "\u00e9\u00e8", "\u00e9", "\u00e9\u00e8", '\u00e9'));
        char c = "\u00e9".charAt(0); Object o = c; System.out.println(o + " " + o.getClass().getSimpleName() + " " + Character.valueOf(c) + " " + (c == '\u00e9'));
        }
    public static void main(String[] a) throws Exception { part1(); part2(); }
}
