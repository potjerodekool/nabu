import java.util.*;
import java.util.stream.*;
import java.util.function.*;

public class ApiCollectionsTest {
    interface C { Object run() throws Exception; }
    static void t(String n, C c) {
        try { System.out.println(n + " = " + c.run()); }
        catch (Throwable e) { System.out.println(n + " ! " + e.getClass().getName() + ": " + e.getMessage()); }
    }
    public static void main(String[] args) {
        t("deque", () -> { ArrayDeque<Integer> d = new ArrayDeque<>(); d.push(1); d.addLast(2); d.offerFirst(0); return d + " " + d.peekLast() + d.pop() + d; });
        t("pq", () -> { PriorityQueue<String> q = new PriorityQueue<>(Comparator.reverseOrder()); q.addAll(List.of("b","a","c")); return q.poll() + q.poll() + q.size(); });
        t("linked", () -> { LinkedList<Integer> l = new LinkedList<>(List.of(1,2,3)); ListIterator<Integer> it = l.listIterator(); it.next(); it.add(9); it.next(); it.remove(); return l; });
        t("cme", () -> { List<Integer> l = new ArrayList<>(List.of(1,2,3)); for (Integer i : l) l.add(i); return l; });
        t("immut", () -> { List.of(1).add(2); return 0; });
        t("unmod", () -> { Collections.unmodifiableMap(new HashMap<>()).put(1,2); return 0; });
        t("ioob", () -> new ArrayList<>(List.of(1)).get(3));
        t("nosuch", () -> new TreeSet<Integer>().first());
        t("iter", () -> new ArrayList<Integer>().iterator().next());
        t("treenav", () -> { TreeMap<Integer,String> m = new TreeMap<>(Map.of(1,"a",5,"b",9,"c")); return m.floorKey(4) + " " + m.ceilingEntry(6) + m.headMap(5, true) + m.descendingMap() + m.pollFirstEntry(); });
        t("sublist", () -> { List<Integer> l = new ArrayList<>(IntStream.range(0,10).boxed().toList()); l.subList(2,5).clear(); Collections.rotate(l, 2); return l; });
        t("shuffle", () -> { List<Integer> l = new ArrayList<>(IntStream.range(0,10).boxed().toList()); Collections.shuffle(l, new Random(42)); return l + " " + Collections.max(l) + Collections.frequency(l, 3) + Collections.binarySearch(List.of(1,3,5), 5); });
        t("identity", () -> { Map<String,Integer> m = new IdentityHashMap<>(); String a = new String("k"), b = new String("k"); m.put(a,1); m.put(b,2); return m.size(); });
        t("weak", () -> { Map<String,Integer> m = new WeakHashMap<>(); m.put("x",1); return m; });
        t("bitset", () -> { BitSet b = new BitSet(); b.set(1); b.set(70); b.set(3,6); return b + " " + b.cardinality() + " " + b.nextClearBit(3) + Arrays.toString(b.toLongArray()); });
        t("arrays", () -> { int[] a = {5,2,8,1}; Arrays.sort(a); int[] f = new int[3]; Arrays.fill(f, 7); return Arrays.binarySearch(a, 5) + Arrays.toString(Arrays.copyOfRange(a,1,3)) + Arrays.hashCode(a) + Arrays.equals(a,f) + Arrays.mismatch(a,f) + Arrays.stream(f).sum() + Arrays.compare(a,f); });
        t("sortbig", () -> { Random r = new Random(7); double[] d = r.doubles(5000).toArray(); Arrays.parallelSort(d); long[] l = r.longs(3).toArray(); return d[0] + " " + d[4999] + Arrays.toString(l); });
        t("aslist", () -> { Integer[] a = {3,1,2}; List<Integer> l = Arrays.asList(a); Collections.sort(l); return l + Arrays.toString(a); });
        t("mapops", () -> { Map<String,Integer> m = new LinkedHashMap<>(); m.merge("a",1,Integer::sum); m.merge("a",1,Integer::sum); m.computeIfAbsent("b", k -> 5); m.computeIfPresent("b", (k,v) -> v*2); m.putIfAbsent("c", 3); m.replaceAll((k,v) -> v+1); return m + " " + m.getOrDefault("z", -1) + m.keySet() + m.values() + m.entrySet().iterator().next(); });
        t("lru", () -> { Map<Integer,Integer> m = new LinkedHashMap<>(16, .75f, true) { protected boolean removeEldestEntry(Map.Entry<Integer,Integer> e) { return size() > 2; } }; m.put(1,1); m.put(2,2); m.get(1); m.put(3,3); return m; });
        t("hashorder", () -> new HashSet<>(List.of("pear","apple","fig","kiwi","banana","date")));
        t("hashes", () -> List.of(1,2).hashCode() + " " + Map.of("a",1).hashCode() + " " + Objects.hash(1,"a",null) + " " + Double.valueOf(1.5).hashCode() + " " + Long.valueOf(-1).hashCode() + " " + Boolean.TRUE.hashCode() + " " + Float.valueOf(2f).hashCode() + " " + Character.valueOf('a').hashCode());
        t("flat", () -> Stream.of(List.of(1,2), List.of(3)).flatMap(List::stream).map(String::valueOf).collect(Collectors.joining(",", "[", "]")));
        t("iterate", () -> Stream.iterate(1, i -> i < 50, i -> i*3).takeWhile(i -> i < 30).toList() + "" + IntStream.iterate(0, i->i+1).dropWhile(i->i<3).limit(3).boxed().toList());
        t("group", () -> Stream.of("aa","b","cc","ddd").collect(Collectors.groupingBy(String::length, TreeMap::new, Collectors.counting())));
        t("part", () -> IntStream.range(0,6).boxed().collect(Collectors.partitioningBy(i -> i%2==0)));
        t("teeing", () -> Stream.of(1,2,3,4).collect(Collectors.teeing(Collectors.summingInt(i->i), Collectors.averagingInt(i->i), (s,a) -> s + "/" + a)));
        t("stats", () -> IntStream.of(3,1,4,1,5).summaryStatistics());
        t("dstats", () -> DoubleStream.of(.1,.2,.3).sum() + " " + Stream.of("a","b").collect(Collectors.toMap(s->s, s->s.hashCode())));
        t("dupkey", () -> Stream.of("a","a").collect(Collectors.toMap(s->s, s->1)));
        t("reuse", () -> { Stream<Integer> s = Stream.of(1); s.count(); return s.count(); });
        t("sorted", () -> Stream.of("bb","a","ccc","aa").sorted(Comparator.comparing(String::length).thenComparing(Function.identity(), Comparator.reverseOrder())).distinct().skip(1).toList());
        t("reduce", () -> Stream.of(1,2,3).reduce(Integer::sum).map(i->i*2).filter(i->i>0).orElseThrow() + " " + IntStream.rangeClosed(1,10).parallel().reduce(1, (a,b)->a*b) + " " + LongStream.range(0,100000).parallel().filter(x->x%7==0).count());
        t("gather", () -> Stream.of(1,2,3,4,5).gather(Gatherers.windowFixed(2)).toList() + "" + Stream.of(1,2,3).gather(Gatherers.scan(() -> 0, Integer::sum)).toList());
        t("mapmulti", () -> Stream.of(1,2).<Integer>mapMulti((x, sink) -> { sink.accept(x); sink.accept(x*10); }).toList());
        t("splitit", () -> { Spliterator<Integer> s = List.of(1,2,3,4).spliterator(); Spliterator<Integer> p = s.trySplit(); StringBuilder b = new StringBuilder(); p.forEachRemaining(b::append); b.append('|'); s.forEachRemaining(b::append); return b; });
        t("enummap", () -> { EnumMap<Thread.State,Integer> m = new EnumMap<>(Thread.State.class); m.put(Thread.State.WAITING, 1); m.put(Thread.State.NEW, 2); return m + " " + EnumSet.complementOf(EnumSet.of(Thread.State.NEW, Thread.State.BLOCKED)); });
        t("toarray", () -> Arrays.toString(List.of("a","b").toArray(new String[0])) + List.of(1,2).toArray().getClass().getSimpleName());
        t("removeif", () -> { List<Integer> l = new ArrayList<>(List.of(1,2,3,4)); l.removeIf(i->i%2==0); l.replaceAll(i->i*7); l.remove(Integer.valueOf(7)); return l + "" + l.indexOf(21) + l.contains(21) + l.reversed(); });
        t("seq", () -> { LinkedHashSet<Integer> s = new LinkedHashSet<>(List.of(1,2,3)); s.addFirst(3); return s + " " + s.getLast() + List.of(1,2).getFirst(); });
        t("string", () -> Collections.nCopies(3,"ab") + " " + Collections.singletonMap(1,2) + Collections.emptyList() + Collections.reverseOrder().compare(1,2));
    }
}
