/** Threads in the interpreter: start, join, sleep, synchronized, a Thread subclass, an uncaught exception in a thread. */
public class ThreadsTest {
    static int counter;
    static final Object LOCK = new Object();

    static class Worker extends Thread {
        final int n;
        int result;
        Worker(int n) { this.n = n; }
        @Override public void run() { int s = 0; for (int i = 1; i <= n; i++) s += i; result = s; }
    }

    public static void main(String[] args) throws Exception {
        Worker[] ws = new Worker[3];
        for (int i = 0; i < ws.length; i++) { ws[i] = new Worker(10 * (i + 1)); ws[i].start(); }
        for (Worker w : ws) w.join();
        System.out.println(ws[0].result + "|" + ws[1].result + "|" + ws[2].result);

        Thread[] ts = new Thread[4];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> {
                for (int k = 0; k < 1000; k++) synchronized (LOCK) { counter++; }
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        System.out.println(counter);

        final String[] box = new String[1];
        Thread t = new Thread(() -> { try { Thread.sleep(20); } catch (InterruptedException e) { } box[0] = "slept"; }, "sleeper");
        t.start();
        t.join();
        System.out.println(box[0] + "|" + t.getName() + "|" + t.isAlive());

        Thread bad = new Thread(() -> { throw new IllegalStateException("boom"); });
        bad.setUncaughtExceptionHandler((th, ex) -> System.out.println("caught " + ex.getMessage()));
        bad.start();
        bad.join();
        final Object lock = new Object();
        final boolean[] ready = { false };
        Thread notifier = new Thread(() -> { synchronized (lock) { ready[0] = true; lock.notifyAll(); } });
        synchronized (lock) {
            notifier.start();
            while (!ready[0]) lock.wait();
        }
        notifier.join();
        System.out.println("notified");
        System.out.println("done");
    }
}
