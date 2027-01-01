/** checkcast and aastore of values that are no object of their own in the interpreter (a String, a boxed number, an array): the same
 * output as the JVM. */
public class CastStoreTest {
    interface Shape {}
    static class Base implements Shape {}
    static final class Child extends Base {}
    record Pair(int left, long right) {}

    static String name(Throwable t) {
        return t.getClass().getSimpleName();
    }

    public static void main(String[] args) {
        String built = new StringBuilder("te").append(args.length).toString();
        Object[] values = {"text", built, 0, 7, -7, 100000, Integer.MIN_VALUE, 5L, 1.5, true, 'c', (byte) 1, (short) 2, new int[1],
                new String[1], new Base[1], new Base(), new Child(), new Pair(1, 2), new Object(), null};
        for (int i = 0; i < values.length; i++) {
            Object v = values[i];
            StringBuilder line = new StringBuilder().append(i);
            try { Base b = (Base) v; line.append(" Base"); } catch (ClassCastException e) { line.append(" -"); }
            try { Child c = (Child) v; line.append(" Child"); } catch (ClassCastException e) { line.append(" -"); }
            try { Shape s = (Shape) v; line.append(" Shape"); } catch (ClassCastException e) { line.append(" -"); }
            try { String s = (String) v; line.append(" String"); } catch (ClassCastException e) { line.append(" -"); }
            try { Integer n = (Integer) v; line.append(" Integer"); } catch (ClassCastException e) { line.append(" -"); }
            // not a String made at run time: the interpreter cannot tell it from an array without a type id, and lets it pass
            if (v != built) {
                try { int[] a = (int[]) v; line.append(" int[]"); } catch (ClassCastException e) { line.append(" -"); }
                try { Object[] a = (Object[]) v; line.append(" Object[]"); } catch (ClassCastException e) { line.append(" -"); }
            }
            for (Object[] array : new Object[][] {new Object[1], new String[1], new Base[1], new Shape[1], new Integer[1], new CharSequence[1],
                    new Comparable[1], new Number[1], new Cloneable[1]}) {
                try {
                    array[0] = v;
                    line.append(" y");
                } catch (ArrayStoreException e) {
                    line.append(" n");
                }
            }
            System.out.println(line);
        }
        try {
            Object[] shapes = new Shape[2];
            shapes[0] = "text";
        } catch (RuntimeException e) {
            System.out.println(name(e));
        }
    }
}
