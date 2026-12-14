import java.math.*;
import java.time.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/** A mix of JDK APIs compared against a real JVM: collections, text, math, time, optionals, streams. */
public class OracleMixTest {
    record P(String name, int age) {}
    enum Level { LOW, MID, HIGH }

    public static void main(String[] args) {
        // collections
        Deque<Integer> dq = new ArrayDeque<>(List.of(3, 1, 2));
        dq.addFirst(9); dq.removeLast();
        System.out.println(dq + " " + dq.peekFirst() + " " + dq.size());
        PriorityQueue<String> pq = new PriorityQueue<>(Comparator.comparing(String::length).thenComparing(Comparator.reverseOrder()));
        pq.addAll(List.of("ccc", "a", "bb", "b", "dddd"));
        StringBuilder order = new StringBuilder();
        while (!pq.isEmpty()) order.append(pq.poll()).append(' ');
        System.out.println(order.toString().trim());
        TreeMap<String, Integer> tm = new TreeMap<>(Map.of("b", 2, "a", 1, "d", 4, "c", 3));
        System.out.println(tm + " " + tm.firstKey() + " " + tm.headMap("c") + " " + tm.ceilingKey("bb") + " " + tm.descendingMap());
        LinkedHashMap<String, Integer> lhm = new LinkedHashMap<>();
        lhm.put("z", 1); lhm.put("y", 2); lhm.merge("z", 10, Integer::sum); lhm.computeIfAbsent("x", k -> 7); lhm.compute("y", (k, v) -> v == null ? 0 : v * 3);
        System.out.println(lhm);
        EnumMap<Level, String> em = new EnumMap<>(Level.class);
        em.put(Level.HIGH, "h"); em.put(Level.LOW, "l");
        System.out.println(em + " " + EnumSet.complementOf(EnumSet.of(Level.MID)));
        List<Integer> nums = new ArrayList<>(List.of(5, 3, 8, 1, 9, 2));
        Collections.sort(nums); Collections.reverse(nums); Collections.swap(nums, 0, 5); Collections.rotate(nums, 2);
        System.out.println(nums + " " + Collections.max(nums) + " " + Collections.binarySearch(List.of(1, 3, 5, 7), 5) + " " + Collections.frequency(List.of(1, 2, 1), 1));
        BitSet bs = new BitSet(); bs.set(1); bs.set(5); bs.set(64);
        System.out.println(bs + " " + bs.cardinality() + " " + bs.nextSetBit(2) + " " + bs.length());
        Iterator<Integer> it = nums.iterator();
        while (it.hasNext()) if (it.next() % 2 == 0) it.remove();
        System.out.println(nums + " " + nums.subList(1, 3) + " " + nums.indexOf(9));
        int[] arr = { 5, 2, 9, 1 };
        Arrays.sort(arr);
        System.out.println(Arrays.toString(arr) + " " + Arrays.binarySearch(arr, 5) + " " + Arrays.stream(arr).sum() + " " + Arrays.equals(arr, new int[] { 1, 2, 5, 9 }) + " " + Arrays.hashCode(arr)
            + " " + Arrays.toString(Arrays.copyOfRange(arr, 1, 6)));
        Integer[] boxed = { 3, 1, 2 };
        Arrays.sort(boxed, Collections.reverseOrder());
        System.out.println(Arrays.asList(boxed));

        // strings and text
        String s = "  The quick brown fox  ";
        System.out.println(s.trim().toUpperCase() + "|" + s.strip().replace(' ', '_') + "|" + String.join("-", s.trim().split("\\s+")) + "|" + s.isBlank() + "|" + "ab".repeat(3)
            + "|" + "Hello".chars().sum() + "|" + "a,b;c".split("[,;]").length + "|" + "x".compareTo("y") + "|" + "Mixed".toLowerCase().contains("xe"));
        System.out.println(String.format("%08.3f|%+d|%,d|%10s|%-10s|%c|%b|%e|%o", 3.14159, 5, 1234567, "r", "l", 'q', true, 12345.678, 64));
        System.out.println("text block:\n" + """
            one
              two
            """.stripTrailing());
        System.out.println(Integer.toBinaryString(42) + " " + Integer.toHexString(-1) + " " + Long.parseLong("123456789012") + " " + Integer.parseInt("-17") + " " + Integer.MAX_VALUE + 1
            + " " + Integer.bitCount(255) + " " + Integer.reverse(1) + " " + Long.numberOfTrailingZeros(64) + " " + Character.isDigit('7') + " " + Character.toUpperCase('q') + " " + (int) Character.forDigit(11, 16));
        System.out.println(Double.compare(0.0, -0.0) + " " + Double.isNaN(0.0 / 0) + " " + (float) 1 / 3 + " " + 10.0 / 3 + " " + Math.round(2.5) + " " + Math.round(-2.5) + " " + Math.floorMod(-7, 3) + " " + (-7 % 3)
            + " " + Math.hypot(3, 4) + " " + Math.pow(2, 10) + " " + (long) 1e19 + " " + (int) Double.NaN + " " + (byte) 200 + " " + (char) 66 + " " + (5 / 2) + " " + (5 >> 1) + " " + (-5 >>> 28));

        // big numbers
        BigInteger b = BigInteger.valueOf(2).pow(100).add(BigInteger.ONE);
        System.out.println(b + " " + b.mod(BigInteger.valueOf(97)) + " " + b.bitLength() + " " + new BigInteger("123456789123456789").multiply(new BigInteger("987654321987654321")) + " " + BigInteger.TEN.gcd(BigInteger.valueOf(4)));
        BigDecimal d = new BigDecimal("10.25").multiply(new BigDecimal("3")).setScale(1, RoundingMode.HALF_UP);
        System.out.println(d + " " + new BigDecimal("1").divide(new BigDecimal("3"), 5, RoundingMode.DOWN) + " " + d.compareTo(BigDecimal.TEN) + " " + new BigDecimal("2.50").stripTrailingZeros());

        // time
        LocalDate day = LocalDate.of(2024, 2, 28).plusDays(2);
        System.out.println(day + " " + day.getDayOfWeek() + " " + day.isLeapYear() + " " + Duration.ofMinutes(135) + " " + Period.between(LocalDate.of(2020, 1, 15), day)
            + " " + LocalDateTime.of(2024, 3, 1, 13, 5).plusHours(30) + " " + java.time.temporal.ChronoUnit.DAYS.between(LocalDate.of(2024, 1, 1), day));

        // optional, functional, streams
        Optional<String> opt = Optional.of("v").map(x -> x + "!").filter(x -> x.length() > 1);
        System.out.println(opt + " " + Optional.empty().isPresent() + " " + opt.orElse("none") + " " + Optional.ofNullable((String) null).or(() -> Optional.of("alt")).get());
        Function<Integer, Integer> inc = x -> x + 1;
        BiFunction<Integer, Integer, Integer> mul = (x, y) -> x * y;
        Supplier<List<String>> sup = ArrayList::new;
        List<String> made = sup.get(); made.add("k");
        System.out.println(inc.andThen(x -> x * 2).compose((Integer x) -> x - 3).apply(10) + " " + mul.apply(6, 7) + " " + made + " " + Stream.iterate(1, x -> x * 2).limit(8).map(String::valueOf).collect(Collectors.joining(",", "[", "]")));
        List<P> people = List.of(new P("ann", 31), new P("bob", 25), new P("cy", 31), new P("di", 19));
        TreeMap<Integer, List<String>> byAge = people.stream().collect(Collectors.groupingBy(P::age, TreeMap::new, Collectors.mapping(P::name, Collectors.toList())));
        System.out.println(byAge);
        System.out.println(people.stream().mapToInt(P::age).summaryStatistics());
        System.out.println(people.stream().sorted(Comparator.comparingInt(P::age).thenComparing(P::name, Comparator.reverseOrder())).map(P::name).toList()
            + " " + people.stream().collect(Collectors.partitioningBy(p -> p.age() > 24, Collectors.counting())) + " " + people.stream().anyMatch(p -> p.name().startsWith("d"))
            + " " + IntStream.rangeClosed(1, 5).boxed().reduce(1, (x, y) -> x * y) + " " + people.stream().map(P::age).distinct().count()
            + " " + people.stream().collect(Collectors.toMap(P::name, P::age)).entrySet().stream().sorted(Map.Entry.comparingByKey()).map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(";")));
        System.out.println(new P("z", 1) + " " + new P("z", 1).equals(new P("z", 1)) + " " + (new P("z", 1).hashCode() == new P("z", 1).hashCode()) + " " + Level.valueOf("MID").ordinal() + " " + Level.values().length);
        Object o = people.get(0);
        String r = switch (o) { case P(String n, int a) when a > 30 -> "old " + n; case P p -> "young"; default -> "?"; };
        System.out.println(r);
        try { List.of(1).add(2); } catch (UnsupportedOperationException e) { System.out.println("UOE " + e.getMessage()); }
        System.out.println(System.mapLibraryName("net") + " " + "h".getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
    }
}
