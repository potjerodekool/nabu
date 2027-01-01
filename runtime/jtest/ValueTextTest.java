import java.util.List;
import java.util.function.Function;
import java.util.stream.IntStream;

/** Long division by zero, the text of boxes, and of the smallest floating point numbers: the same output as the JVM. */
public class ValueTextTest {
    static long[] longs = {7L, 0L, -1L, Long.MIN_VALUE};

    public static void main(String[] args) {
        for (int i = 0; i < 20; i++) {   // often enough to be compiled by the JIT
            for (long d : longs) {
                try {
                    System.out.println(longs[3] / d + " " + longs[3] % d);
                } catch (ArithmeticException e) {
                    System.out.println(e.getMessage());
                }
            }
        }
        Function<Object, String> text = Object::toString;
        Function<Object, Integer> hash = Object::hashCode;
        for (Object x : List.of(0, false, true, 'a', (short) 0, (byte) 0, 0L, 0.0, 0.0f, 5)) {
            System.out.println(x.toString() + " " + text.apply(x) + " " + hash.apply(x));
        }
        System.out.println(IntStream.range(0, 5).boxed().map(Object::toString).reduce("", String::concat));
        for (double d : new double[] {Double.MIN_VALUE, 2 * Double.MIN_VALUE, Double.MIN_NORMAL, 1.0e-320, 1e23, 2e-3, 1e7, 100.0}) {
            System.out.println(String.valueOf(d) + " " + d);
        }
        for (float f : new float[] {Float.MIN_VALUE, Float.MIN_NORMAL, 1.0e10f, 3.3f}) {
            System.out.println(String.valueOf(f) + " " + f);
        }
    }
}
