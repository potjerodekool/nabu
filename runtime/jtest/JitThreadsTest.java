/** Compiled code on several threads at once: recursion that throws (the pending exception is per thread), loops, and shared counters. */
public class JitThreadsTest {
    static int depthDiv(int n, int d) { return n == 0 ? 100 / d : depthDiv(n - 1, d) + 1; }
    static long fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
    static long loop(int n) { long s = 0; for (int i = 0; i < n; i++) s += i % 7; return s; }

    public static void main(String[] args) throws Exception {
        final int threads = 4;
        final long[] sums = new long[threads];
        final int[] caught = new int[threads];
        final int[] fine = new int[threads];
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            ts[t] = new Thread(() -> {
                for (int round = 0; round < 3000; round++) {
                    try {
                        // thread 0 and 2 divide by zero at the bottom of the recursion, 1 and 3 do not
                        fine[id] += depthDiv(20, id % 2 == 0 ? 0 : 5);
                    } catch (ArithmeticException e) { caught[id]++; }
                    sums[id] += fib(10) + loop(1000);
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        for (int t = 0; t < threads; t++) System.out.println("thread " + t + " sum " + sums[t] + " caught " + caught[t] + " fine " + fine[t]);
    }
}
