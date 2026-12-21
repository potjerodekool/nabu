import java.util.*;

/** Arrays.sort(int[]) is a native: it sorts a big array in a moment (it was a bubble sort) and, while it runs, the other threads go on. */
public class NativeSortTest {
    static volatile boolean done;
    static volatile long sortMs;
    public static void main(String[] a) throws Exception {
        int[] x = new int[2_000_000];
        long seed = 88172645463325252L;
        for (int i = 0; i < x.length; i++) { seed ^= seed << 13; seed ^= seed >>> 7; seed ^= seed << 17; x[i] = (int) seed; }
        Thread w = new Thread(() -> { long t = System.nanoTime(); Arrays.sort(x); sortMs = (System.nanoTime() - t) / 1_000_000; done = true; });
        w.start();
        int ticks = 0;
        while (!done) { Thread.sleep(20); ticks++; }
        w.join();
        boolean sortedOk = true;
        for (int i = 1; i < x.length; i++) if (x[i - 1] > x[i]) { sortedOk = false; break; }
        int[] small = { 5, -3, 9, 0, -3, Integer.MAX_VALUE, Integer.MIN_VALUE };
        Arrays.sort(small);
        System.out.println("sorted " + sortedOk + " others went on " + (ticks >= 3 || sortMs < 100) + " " + Arrays.toString(small));
    }
}
