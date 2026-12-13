import java.util.*;
import java.util.concurrent.atomic.*;

/** A thread that spins without ever blocking must not keep the others waiting. */
public class PreemptionTest {
    static volatile boolean flag = false;
    static volatile int counter = 0;
    static int plain = 0;

    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    static long fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }

    public static void main(String[] args) throws Exception {
        // a spin wait on a volatile flag: the setter must get its turn
        Thread setter = new Thread(() -> { flag = true; });
        Thread spinner = new Thread(() -> { while (!flag) { } });
        spinner.start();
        setter.start();
        spinner.join(5000);
        check("spin wait ends", spinner.isAlive(), false);

        // the main thread spins on a flag that a worker sets
        flag = false;
        new Thread(() -> { flag = true; }).start();
        long spins = 0;
        while (!flag && spins < 2_000_000_000L) spins++;
        check("main spin wait ends", flag, true);

        // a long computation in one thread does not stop the other from making progress
        AtomicInteger ticks = new AtomicInteger();
        Thread ticker = new Thread(() -> { for (int i = 0; i < 50; i++) { ticks.incrementAndGet(); try { Thread.sleep(2); } catch (InterruptedException e) { return; } } });
        ticker.start();
        long f = fib(24);
        ticker.join();
        check("compute and tick", f + "|" + ticks.get(), "46368|50");

        // many threads that all spin a while and count: nothing is lost
        AtomicInteger total = new AtomicInteger();
        Thread[] ts = new Thread[4];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> { for (int k = 0; k < 20000; k++) total.incrementAndGet(); });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("busy counters", total.get(), 80000);

        // synchronized counters under preemption
        Object lock = new Object();
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> { for (int k = 0; k < 5000; k++) { synchronized (lock) { plain++; } } });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("synchronized counter", plain, 20000);

        // a daemon-style busy thread and join with a timeout
        Thread busy = new Thread(() -> { long x = 0; while (!Thread.currentThread().isInterrupted()) x++; });
        busy.start();
        Thread.sleep(50);
        check("busy is alive", busy.isAlive(), true);
        busy.interrupt();
        busy.join(5000);
        check("busy ends after interrupt", busy.isAlive(), false);
    }
}
