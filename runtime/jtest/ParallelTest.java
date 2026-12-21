/** Two threads that call methods, take a monitor and join: the probe of runtime/run-interp-tsan.sh (NABU_INTERP_PARALLEL=1). */
public class ParallelTest {
    static int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
    static volatile int total;
    public static void main(String[] a) throws Exception {
        Thread[] ts = new Thread[2];
        for (int i = 0; i < ts.length; i++) {
            final int k = i;
            ts[i] = new Thread(() -> { int s = 0; for (int j = 0; j < 20; j++) s += fib(15 + (k + j) % 3); synchronized (ParallelTest.class) { total += s; } });
        }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        System.out.println("total " + total);
    }
}
