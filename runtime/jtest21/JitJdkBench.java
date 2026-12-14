import java.util.*;
public class JitJdkBench {
    public static void main(String[] a) {
        long t0 = System.nanoTime();
        long t1;
        Map<Integer, Integer> m = new HashMap<>();
        for (int i = 0; i < 200000; i++) m.merge(i % 5000, 1, Integer::sum);
        t1 = System.nanoTime(); System.out.println("map " + (t1 - t0) / 1000000);
        List<Integer> l = new ArrayList<>();
        Random r = new Random(1);
        for (int i = 0; i < 100000; i++) l.add(r.nextInt(1000000));
        long t2 = System.nanoTime(); System.out.println("fill " + (t2 - t1) / 1000000);
        Collections.sort(l);
        long t3 = System.nanoTime(); System.out.println("sort " + (t3 - t2) / 1000000);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 100000; i++) sb.append(i % 10);
        long h = 0; for (int x : l) h += x;
        System.out.println(m.size() + " " + l.get(500) + " " + sb.length() + " " + h);
        System.out.println("ms " + (System.nanoTime() - t0) / 1000000);
    }
}
