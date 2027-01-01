import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Division by zero and over the edges, and the texts of numbers: the same output as the JVM. */
public class ArithmeticTest {
    static long[] longs = {0L, 1L, -1L, 7L, Long.MIN_VALUE, Long.MAX_VALUE};
    static int[] ints = {0, 1, -1, 7, Integer.MIN_VALUE, Integer.MAX_VALUE};
    static double[] doubles = {271646.89256530005, Double.MIN_VALUE, Double.POSITIVE_INFINITY, Double.MAX_VALUE, -0.0, 0.1, 1.0e7, 1.0e-3,
            9.999999e-4, 100.0, 1.0e21, 123456789.0, Double.NaN, 4.9e-322, 2.2250738585072014E-308};

    public static void main(String[] args) {
        for (long a : longs) {
            for (long b : longs) {
                try {
                    System.out.println(a / b);
                } catch (ArithmeticException e) {
                    System.out.println("q " + e.getMessage());
                }
                try {
                    System.out.println(a % b);
                } catch (ArithmeticException e) {
                    System.out.println("r " + e.getMessage());
                }
            }
        }
        for (int a : ints) {
            for (int b : ints) {
                try {
                    System.out.println((a / b) + " " + (a % b));
                } catch (ArithmeticException e) {
                    System.out.println("i " + e.getMessage());
                }
            }
        }
        for (double d : doubles) {
            System.out.println(String.valueOf(d) + " " + (float) d + " " + String.valueOf(d).hashCode());
        }
        System.out.println(IntStream.range(0, Integer.MAX_VALUE & 15).boxed().map(Object::toString).reduce("", String::concat));
        System.out.println(IntStream.range(0, 12).boxed().map(Object::toString).reduce("", String::concat).hashCode());
        for (Object o : new Object[] {0, -1, 7, (short) 0, (short) -2, (byte) 0, (byte) -1, 'a', true, false, 0L, 5L, 1.5, 0.0, 2.5f}) {
            Supplier<String> text = o::toString;
            System.out.println(text.get() + " " + Stream.of(o).map(Object::toString).findFirst().get());
        }
        System.out.println(IntStream.range(0, 12).mapToObj(Integer::toString).collect(Collectors.joining(",")));
    }
}
