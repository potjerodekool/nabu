import java.math.*;
import java.util.*;
public class FormatTest {
    static void f(String fmt, Object... a) { try { System.out.println(String.format(fmt, a)); } catch (Exception e) { System.out.println(e.getClass().getName()); } }
    public static void main(String[] x) {
        f("%,d|%,.2f|%(d|%+.1f|% d", 1234567, 9876543.215, -5, 2.0, 42);
        f("%e|%.3e|%E|%g|%.3g|%G", 12345.678, 0.000123456, 1e10, 0.0001234, 123456.0, 1e-5);
        f("%o|%x|%X|%#x|%#o|%08X", 64, 255, 255, 255, 8, 48879);
        f("%b|%B|%b|%b", true, false, null, "x");
        f("%s|%S|%10s|%-10s|%.2s|%10.3s|", "hello", "hello", "hi", "hi", "hello", "hello");
        f("%c|%C|%c|%5c|", 'a', 'b', 65, 'z');
        f("%d|%d|%d|%d", (byte) -5, (short) -300, 123456789012L, new BigInteger("123456789012345678901234567890"));
        f("%x|%x|%x", 255, 65535, 4294967295L);
        f("%.2f|%10.4f|%-10.1f|%f", new BigDecimal("3.14159"), 2.718281828, 1.25, 1.0f);
        f("%s|%s|%s|%s", 1.0, 1.5f, 100L, new int[0].length);
        f("%h|%h|%n".replace("%n", ""), "hi", 255);
        f("%1$s %2$s %1$s|%<s %s", "a", "b");
        f("%08.3f|%+08d|%-8d|", -3.14159, 42, 42);
        f("%.0f|%.0f|%.0f|%.1f", 0.5, 1.5, 2.5, 0.05);
        f("%s %s", "only");
        f("%d", "str");
        f("%q", 1);
        f("%5%|%-5%|");
        f("%b %s %d", true, Optional.of(3), Integer.MIN_VALUE);
        f("%f %f %f", Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
        f("%10.2e|%-12.4E|", 123.456, 0.00123);
        f("%s", (Object) null);
        f("%s|%s", List.of(1, 2), Map.of("k", 1));
        System.out.printf("%s=%d%n", "x", 7); System.out.print(1.5); System.out.print('c'); System.out.print(10L); System.out.print(true); System.out.print((Object) "o"); System.out.println();
        System.out.println(String.format(Locale.US, "%,.3f", 1234.5678) + " " + "%d items".formatted(3));
    }
}
