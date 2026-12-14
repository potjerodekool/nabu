import java.math.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import java.util.stream.*;

public class JdkApiTest {
    record Point(int x, int y) { Point { if (x < 0) throw new IllegalArgumentException("neg"); } int sum() { return x + y; } }
    sealed interface Shape permits Circle, Rect {}
    record Circle(double r) implements Shape {}
    record Rect(double w, double h) implements Shape {}
    enum Color { RED, GREEN, BLUE; Color next() { return values()[(ordinal() + 1) % values().length]; } }
    static String t(String n, java.util.concurrent.Callable<Object> c) {
        try { return n + "=" + c.call(); } catch (Throwable e) { return n + "!" + e.getClass().getName() + ":" + e.getMessage(); }
    }
    public static void main(String[] a) {
        List<String> out = new ArrayList<>();
        out.add(t("stream1", () -> IntStream.rangeClosed(1, 10).filter(i -> i % 2 == 0).boxed().collect(Collectors.toList())));
        out.add(t("stream2", () -> Stream.of("a", "bb", "ccc", "dd").collect(Collectors.groupingBy(String::length, TreeMap::new, Collectors.counting()))));
        out.add(t("stream3", () -> Stream.of("x", "y", "z").collect(Collectors.joining(",", "[", "]"))));
        out.add(t("stream4", () -> IntStream.range(0, 5).mapToObj(Integer::toString).collect(Collectors.joining("-"))));
        out.add(t("stream5", () -> Stream.of(3, 1, 2).sorted(Comparator.reverseOrder()).map(String::valueOf).toList()));
        out.add(t("stream6", () -> DoubleStream.of(1.5, 2.5).sum() + " " + IntStream.of(4, 8).average().getAsDouble() + " " + IntStream.of(1, 2, 3).summaryStatistics()));
        out.add(t("record", () -> new Point(1, 2) + " " + new Point(1, 2).equals(new Point(1, 2)) + " " + new Point(3, 4).sum() + " " + new Point(1, 2).hashCode()));
        out.add(t("record2", () -> new Point(-1, 2)));
        out.add(t("switch", () -> { Shape s = new Rect(2, 3); return switch (s) { case Circle c -> c.r(); case Rect r -> r.w() * r.h(); }; }));
        out.add(t("enum", () -> Color.BLUE.next() + " " + Color.valueOf("GREEN").ordinal() + " " + EnumSet.allOf(Color.class) + " " + new EnumMap<Color, Integer>(Map.of(Color.RED, 1))));
        out.add(t("optional", () -> Optional.of("a").map(String::toUpperCase).orElse("z") + Optional.empty().isPresent() + Optional.ofNullable(null).or(() -> Optional.of("q")).get()));
        out.add(t("bigdec", () -> new BigDecimal("1.10").add(new BigDecimal("2.205")).setScale(2, RoundingMode.HALF_UP) + " " + new BigDecimal("10").divide(new BigDecimal("3"), 5, RoundingMode.DOWN) + " " + BigInteger.valueOf(2).pow(100) + " " + new BigInteger("123456789").mod(BigInteger.valueOf(97))));
        out.add(t("regex", () -> { Matcher m = Pattern.compile("(\\w+)@(\\w+)\\.com").matcher("hi bob@site.com and al@x.com"); StringBuilder sb = new StringBuilder(); while (m.find()) sb.append(m.group(1)).append('/').append(m.group(2)).append(';'); return sb + " " + "a1b22c333".replaceAll("[0-9]+", "#") + " " + "x,y;z".split("[,;]").length; }));
        out.add(t("time", () -> LocalDate.of(2024, 2, 28).plusDays(2) + " " + Duration.ofMinutes(135) + " " + LocalDate.of(2024, 3, 15).getDayOfWeek() + " " + Period.between(LocalDate.of(2020, 1, 1), LocalDate.of(2024, 3, 15))));
        out.add(t("timefmt", () -> LocalDateTime.of(2024, 5, 6, 7, 8, 9).format(DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")) + " " + LocalDate.parse("2024-12-25").getMonth() + " " + DateTimeFormatter.ISO_LOCAL_DATE.format(LocalDate.of(1999, 1, 2))));
        out.add(t("coll", () -> { Deque<Integer> d = new ArrayDeque<>(); d.push(1); d.addLast(2); d.offerFirst(0); PriorityQueue<Integer> pq = new PriorityQueue<>(List.of(5, 1, 3)); LinkedHashMap<String, Integer> lm = new LinkedHashMap<>(); lm.put("b", 1); lm.put("a", 2); lm.merge("b", 5, Integer::sum); return d + " " + pq.poll() + pq.poll() + " " + lm + " " + new TreeSet<>(List.of(3, 1, 2)).descendingSet() + " " + Collections.max(List.of(4, 9, 2)); }));
        out.add(t("sb", () -> new StringBuilder("hello").reverse().insert(0, "[").append(']').deleteCharAt(1).replace(0, 1, "<<") + " " + "  trim ".strip() + "|" + "ab".repeat(3) + " " + String.join("/", List.of("p", "q")) + " " + "Hello".chars().sum() + " " + "a-b-c".lastIndexOf('-')));
        out.add(t("textblock", () -> """
            hi
              there \
            joined
            """));
        out.add(t("fmt", () -> String.format("%5d|%-5s|%05.1f|%,d|%b|%c|%e|%10.3e", 42, "ab", 3.14159, 1234567, true, 'z', 12345.678, 0.000123)));
        out.add(t("math", () -> Math.floorMod(-7, 3) + " " + Math.round(2.5) + Math.round(-2.5) + " " + Math.hypot(3, 4) + " " + (int) Math.signum(-3.0) + " " + Integer.MAX_VALUE + 1 + " " + (Integer.MAX_VALUE + 1) + " " + Long.MIN_VALUE + " " + (0.1 + 0.2) + " " + (float) 1 / 3 + " " + 1e-5 + " " + 100.0 / 3));
        out.add(t("char", () -> Character.getNumericValue('7') + " " + Character.isLetter('é') + " " + (char) ('a' + 2) + " " + Character.toChars(0x1F600).length + " " + "naïve".toUpperCase() + " " + "ß".toUpperCase() + " " + Character.getType('A')));
        out.add(t("exc2", () -> { int[] z = new int[2]; return z[3]; }));
        out.add(t("exc3", () -> Integer.parseInt("12x")));
        out.add(t("exc4", () -> List.of(1).add(2)));
        out.add(t("exc5", () -> new ArrayList<>(List.of(1, 2)).get(5)));
        
        out.add(t("exc7", () -> 5 / (a == null ? 0 : a.length)));
        out.add(t("lambda", () -> { Function<Integer, Function<Integer, Integer>> add = x -> y -> x + y; BiFunction<Integer, Integer, Integer> mul = (x, y) -> x * y; Supplier<List<String>> sup = ArrayList::new; return add.apply(2).apply(3) + " " + mul.andThen(x -> x * 2).apply(3, 4) + " " + sup.get(); }));
        out.add(t("sort", () -> { List<String> l = new ArrayList<>(List.of("pear", "fig", "apple", "kiwi")); l.sort(Comparator.comparing(String::length).thenComparing(Comparator.naturalOrder())); int[] arr = {5, 3, 9, 1}; Arrays.sort(arr); return l + " " + Arrays.toString(arr) + " " + Arrays.binarySearch(arr, 5) + " " + Arrays.stream(arr).max().getAsInt(); }));
        out.add(t("uuid", () -> UUID.nameUUIDFromBytes("x".getBytes()).toString() + " " + UUID.fromString("123e4567-e89b-12d3-a456-426614174000").version()));
        out.add(t("base64", () -> Base64.getEncoder().encodeToString("hello world".getBytes()) + " " + new String(Base64.getDecoder().decode("aGk="))));
        out.add(t("hex", () -> HexFormat.of().formatHex(new byte[] {1, -1, 16}) + " " + Integer.toBinaryString(42) + " " + Long.toHexString(-1L) + " " + Integer.parseInt("-ff", 16) + " " + Integer.bitCount(255)));
        out.add(t("objects", () -> Objects.hash(1, "a", 2.0) + " " + Objects.requireNonNullElse(null, "d") + " " + Arrays.hashCode(new int[] {1, 2}) + " " + List.of(1, 2).hashCode() + " " + "abc".hashCode() + " " + Map.of("k", 1).hashCode() + " " + Double.hashCode(1.5) + " " + Boolean.hashCode(true)));
        for (String s : out) System.out.println(s);
    }
}
