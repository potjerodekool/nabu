import java.util.*;

/** Arrays.sort(int[]) is a native: it sorts a big array in a moment (it was a bubble sort) and, while it runs, the other threads go on. */
public class NativeSortTest {
    static volatile boolean done;
    public static void main(String[] a) throws Exception {
        int[] x = new int[2_000_000];
        for (int i = 0; i < x.length; i++) x[i] = (int) ((i * 2654435761L) >>> 7);
        Thread w = new Thread(() -> { Arrays.sort(x); done = true; });
        w.start();
        int ticks = 0;
        while (!done) { Thread.sleep(20); ticks++; }
        w.join();
        boolean sortedOk = true;
        for (int i = 1; i < x.length; i++) if (x[i - 1] > x[i]) { sortedOk = false; break; }
        int[] small = { 5, -3, 9, 0, -3, Integer.MAX_VALUE, Integer.MIN_VALUE };
        Arrays.sort(small);
        System.out.println("sorted " + sortedOk + " others went on " + (ticks >= 3) + " " + Arrays.toString(small));
    }
}
