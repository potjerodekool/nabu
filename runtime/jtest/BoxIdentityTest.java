import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Boxed Integers, Shorts and Characters inside and outside the cache, through the library: the same output as the JVM. */
public class BoxIdentityTest {
    static int[] values = {0, 1, -1, 127, -128, 128, -129, 1000, -100000, Integer.MAX_VALUE, Integer.MIN_VALUE};
    static Integer field;
    static int primitive;

    record Pair(Integer left, int right) {
    }

    static <T> T same(T t) {
        return t;
    }

    static void identity(int v) {
        Integer a = v;
        Integer b = Integer.valueOf(v);
        Integer c = same(a);
        System.out.println(v + " " + (a == b) + " " + (a != b) + " " + (a == c) + " " + a.equals(b) + " " + (a == v) + " " + (a.intValue() == b));
    }

    static void operations(int v) {
        Integer a = v;
        Integer b = v;
        Object o = a;
        System.out.println(a + " " + o + " " + o.toString() + " " + String.valueOf(o) + " " + a.hashCode() + " " + o.hashCode());
        System.out.println(o.equals(b) + " " + a.compareTo(b) + " " + a.compareTo(5) + " " + o.equals((long) v) + " " + java.util.Objects.equals(a, b));
        System.out.println((o instanceof Integer) + " " + (o instanceof Number) + " " + (o instanceof Comparable<?>) + " " + o.getClass().getName());
        System.out.println((a + b) + " " + (a * 3) + " " + (-a) + " " + (a < b) + " " + (a >= 7) + " " + (a >> 2) + " " + (long) a + " " + (a / 3.0));
        System.out.println(a.longValue() + " " + a.doubleValue() + " " + a.floatValue() + " " + a.byteValue() + " " + a.shortValue());
        Number n = a;
        System.out.println(n.intValue() + " " + n.longValue() + " " + n.doubleValue());
        System.out.println(String.format("%d %s %x %08d", a, a, a, a) + " " + new StringBuilder().append(o).append(a).toString());
        switch (a) {
            case 1000 -> System.out.println("thousand");
            case -129 -> System.out.println("below");
            default -> System.out.println("other");
        }
        if (o instanceof Integer i && i > 100) {
            System.out.println("big " + i);
        }
        int[] into = new int[2];
        into[0] = a;
        Integer[] boxes = {a, b};
        int from = boxes[1];
        field = a;
        primitive = field;
        System.out.println(into[0] + " " + from + " " + primitive + " " + Arrays.toString(boxes) + " " + Arrays.hashCode(boxes));
        Pair p = new Pair(a, v);
        System.out.println(p + " " + p.equals(new Pair(b, v)) + " " + p.hashCode() + " " + p.left().intValue());
    }

    static void collections() {
        List<Integer> list = new ArrayList<>();
        for (int v : values) {
            list.add(v);
        }
        System.out.println(list + " " + list.contains(1000) + " " + list.indexOf(-129) + " " + list.hashCode());
        list.remove(Integer.valueOf(1000));
        Collections.sort(list);
        System.out.println(list + " " + Collections.max(list) + " " + Collections.min(list) + " " + Collections.binarySearch(list, 128));
        list.sort((x, y) -> y.compareTo(x));
        System.out.println(list);
        list.sort(Integer::compare);
        Integer[] array = list.toArray(new Integer[0]);
        Arrays.sort(array, Collections.reverseOrder());
        System.out.println(Arrays.toString(array));
        Map<Integer, Integer> map = new HashMap<>();
        TreeMap<Integer, String> tree = new TreeMap<>();
        for (int v : values) {
            map.merge(v, v, Integer::sum);
            map.merge(v, 1, Integer::sum);
            tree.put(v, "v" + v);
        }
        System.out.println(map.get(1000) + " " + map.containsKey(-100000) + " " + map.get(Integer.MAX_VALUE) + " " + tree);
        System.out.println(tree.firstKey() + " " + tree.ceilingKey(129) + " " + new HashSet<>(list).contains(128));
        System.out.println(list.stream().mapToInt(Integer::intValue).asLongStream().sum() + " " + list.stream().map(String::valueOf).collect(Collectors.joining(",")));
        System.out.println(IntStream.of(values).boxed().reduce(Integer::max).get() + " " + IntStream.range(126, 131).boxed().collect(Collectors.toList()));
    }

    static void functions(int v) {
        Function<Integer, Integer> twice = x -> x * 2;
        BinaryOperator<Integer> add = Integer::sum;
        IntBinaryOperator max = Math::max;
        IntFunction<Integer> box = Integer::valueOf;
        ToIntFunction<Integer> unbox = Integer::intValue;
        Function<Integer, String> text = Integer::toHexString;
        Function<String, Integer> parse = Integer::parseInt;
        System.out.println(twice.apply(v) + " " + add.apply(v, v) + " " + max.applyAsInt(box.apply(v), v) + " " + unbox.applyAsInt(v) + " " + text.apply(v));
        Integer x = parse.apply(Integer.toString(v));
        Integer y = box.apply(v);
        System.out.println(x.equals(y) + " " + (x.intValue() == y) + " " + Math.abs(y) + " " + Integer.compare(x, y) + " " + Integer.signum(y) + " " + Integer.reverse(x));
    }

    static void widths(long v) {
        BinaryOperator<Long> sum = Long::sum;
        BinaryOperator<Double> max = Math::max;
        java.util.function.IntSupplier got = java.util.Optional.of((int) v)::get;
        System.out.println(sum.apply(v, v) + " " + max.apply((double) v, 2.5) + " " + got.getAsInt());
    }

    static void narrow(int v) {
        Short a = (short) v;
        Short b = (short) v;
        Character c = (char) v;
        Character d = (char) v;
        Short s = same(a);
        System.out.println(v + " " + (a == b) + " " + (a == s) + " " + a.equals(b) + " " + java.util.Objects.equals(a, b) + " " + a.hashCode() + " " + a
                + " " + (a + b) + " " + a.compareTo(b) + " " + a.shortValue() + " " + (a.getClass().getSimpleName()));
        System.out.println((c == d) + " " + c.equals(d) + " " + java.util.Objects.equals(c, d) + " " + c.hashCode() + " " + (int) c.charValue() + " " + c.compareTo(d) + " "
                + String.valueOf(c).hashCode() + " " + Character.isLetter(c));
        Comparable<Character> comparable = c;
        List<Character> letters = new ArrayList<>(List.of((char) (v + 1), c, d));
        Collections.sort(letters);
        Boolean yes = v > 0;
        System.out.println(comparable.compareTo((char) (v + 3)) + " " + Character.compare(c, d) + " " + (letters.get(0) == (char) v) + " " + letters.size()
                + " " + yes.compareTo(false) + " " + yes.compareTo(yes) + " " + (yes == Boolean.valueOf(v > 0)));
        Map<Character, Integer> chars = new HashMap<>();
        chars.merge(c, 1, Integer::sum);
        chars.merge(d, 1, Integer::sum);
        List<Short> shorts = new ArrayList<>(List.of(a, b));
        System.out.println(chars.size() + " " + chars.get((char) v) + " " + shorts.contains((short) v) + " " + new HashSet<>(shorts).size()
                + " " + new Pair(v, v).equals(new Pair(v, v)) + " " + new Chars(c, a).equals(new Chars(d, b)) + " " + String.format("%c %d %x", c, a, a));
    }

    record Chars(Character c, Short s) {
    }

    static void reflection(int v) throws Exception {
        Object got = BoxIdentityTest.class.getDeclaredMethod("same", Object.class).invoke(null, v);
        System.out.println(got + " " + got.equals(v));
        java.lang.reflect.Field f = BoxIdentityTest.class.getDeclaredField("primitive");
        f.setAccessible(true);
        f.set(null, Integer.valueOf(v));
        System.out.println(primitive + " " + f.get(null));
        Object array = java.lang.reflect.Array.newInstance(int.class, 1);
        java.lang.reflect.Array.set(array, 0, Integer.valueOf(v));
        System.out.println(java.lang.reflect.Array.get(array, 0));
    }

    public static void main(String[] args) throws Exception {
        for (int v : values) {
            identity(v);
        }
        for (int v : values) {
            operations(v);
        }
        collections();
        for (int v : values) {
            functions(v);
        }
        for (int v : new int[] {0, 65, 127, 128, -128, -129, 200, 1000, 32767, -32768}) {
            narrow(v);
        }
        widths(1000);
        widths(-3);
        reflection(1000);
        reflection(-5);
        Integer nothing = null;
        try {
            int bad = nothing;
            System.out.println(bad);
        } catch (NullPointerException e) {
            System.out.println("npe");
        }
    }
}
