/** Strings in the interpreter: new String(char[] / byte[]), toCharArray, getBytes, chars, lines, strip, String.format. */
public class StringsTest {
    public static void main(String[] args) {
        char[] c = { 'h', 'i' };
        System.out.println(new String(c) + "|" + String.valueOf(c) + "|" + new String(c, 1, 1));
        char[] t = "hey".toCharArray();
        System.out.println(t.length + "" + t[1]);
        byte[] b = "abc".getBytes();
        System.out.println(b.length + "|" + b[2] + "|" + new String(b) + "|" + new String(new byte[] { 104, 105, 106 }, 1, 2));
        String copy = new String("copy");
        System.out.println(copy + "|" + new String().isEmpty());
        System.out.println("abc".chars().sum() + "|" + "a1b2".chars().filter(Character::isDigit).count());
        System.out.println("a\nb\nc".lines().count() + "|" + String.join(",", "a\nb".lines().toList()));
        System.out.println("[" + "  x ".strip() + "]");
        System.out.println(String.format("%5d|%-5s|%.2f|%x|%X|%o", 42, "ab", 3.14159, 255, 255, 8));
        System.out.println(String.format("%08.3f|%,d|%+d|%e|%c|%b|%S|%10.4s|", 3.14159, 1234567, 5, 12345.678, 'z', true, "up", "truncated"));
        System.out.println(String.format("%d%%|%s|%s|%n", 50, null, 2.5).trim());
        System.out.println(String.format("%d|%5.1f|%s", 123456789012L, 2.25, new StringBuilder("sb")));
        StringBuilder sb = new StringBuilder("abc");
        sb.insert(1, "X").reverse().append(1).deleteCharAt(0);
        System.out.println(sb + "|" + sb.indexOf("X") + "|" + sb.indexOf("zz"));
    }
}
