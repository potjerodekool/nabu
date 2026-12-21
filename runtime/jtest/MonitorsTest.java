import java.util.*;
import java.util.concurrent.atomic.*;

/** synchronized as a real monitor: exclusion across sleep and wait, re-entry, wait/notify/notifyAll, holdsLock, BLOCKED. */
public class MonitorsTest {
    static final Object lock = new Object();
    static volatile int inside = 0; static int maxInside = 0;
    static int shared = 0;

    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    static synchronized void staticSection() throws InterruptedException {
        inside++; maxInside = Math.max(maxInside, inside);
        Thread.sleep(10);
        inside--;
    }

    synchronized void instanceSection() throws InterruptedException {
        inside++; maxInside = Math.max(maxInside, inside);
        Thread.sleep(10);
        inside--;
    }

    static final java.util.concurrent.atomic.AtomicInteger in2 = new java.util.concurrent.atomic.AtomicInteger(), max2 = new java.util.concurrent.atomic.AtomicInteger();
    synchronized void slowSection() throws InterruptedException {   // two objects: the counters are atomic, the monitors do not exclude each other
        max2.accumulateAndGet(in2.incrementAndGet(), Math::max);
        // wait for the other object's thread to come in (a slow start on a loaded machine), up to 10 s
        for (long end = System.nanoTime() + 10_000_000_000L; in2.get() < 2 && System.nanoTime() < end; ) Thread.sleep(10);
        Thread.sleep(50);
        in2.decrementAndGet();
    }

    synchronized int reenter(int n) { return n == 0 ? 0 : 1 + reenter(n - 1); }

    public static void main(String[] args) throws Exception {
        // exclusion across a sleep inside the block
        Thread[] ts = new Thread[4];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> {
                for (int k = 0; k < 3; k++) {
                    synchronized (lock) {
                        inside++; maxInside = Math.max(maxInside, inside);
                        try { Thread.sleep(5); } catch (InterruptedException e) {}
                        shared++;
                        inside--;
                    }
                }
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("block exclusion", maxInside + "|" + shared, "1|12");

        inside = 0; maxInside = 0;
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> { try { for (int k = 0; k < 3; k++) staticSection(); } catch (InterruptedException e) {} });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("static method exclusion", maxInside, 1);

        inside = 0; maxInside = 0;
        MonitorsTest same = new MonitorsTest();
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> { try { for (int k = 0; k < 3; k++) same.instanceSection(); } catch (InterruptedException e) {} });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("instance method exclusion", maxInside, 1);

        // two different objects do not exclude each other
        in2.set(0); max2.set(0);
        Thread a = new Thread(() -> { try { new MonitorsTest().slowSection(); } catch (InterruptedException e) {} });
        Thread b = new Thread(() -> { try { new MonitorsTest().slowSection(); } catch (InterruptedException e) {} });
        a.start(); b.start(); a.join(); b.join();
        check("different objects", max2.get(), 2);

        check("reentrant", new MonitorsTest().reenter(5), 5);
        synchronized (lock) { synchronized (lock) { check("holdsLock", Thread.holdsLock(lock), true); } check("still held", Thread.holdsLock(lock), true); }
        check("released", Thread.holdsLock(lock), false);

        // BLOCKED
        Thread holder = new Thread(() -> { synchronized (lock) { try { Thread.sleep(300); } catch (InterruptedException e) {} } });
        holder.start();
        Thread.sleep(80);
        Thread waiter = new Thread(() -> { synchronized (lock) { shared = -1; } });
        waiter.start();
        Thread.sleep(80);
        check("blocked state", waiter.getState().toString(), "BLOCKED");
        holder.join(); waiter.join();
        check("blocked ran after", shared, -1);

        // wait releases the monitor: the notifier can enter while the waiter waits
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        Thread w = new Thread(() -> {
            synchronized (lock) {
                log.add("w:enter");
                try { lock.wait(); } catch (InterruptedException e) {}
                log.add("w:woke");
            }
        });
        w.start();
        Thread.sleep(80);
        synchronized (lock) { log.add("main:enter"); lock.notify(); log.add("main:notified"); }
        w.join();
        check("wait releases", new ArrayList<>(log).toString(), "[w:enter, main:enter, main:notified, w:woke]");

        // notify wakes one, notifyAll wakes all
        AtomicInteger woke = new AtomicInteger();
        Object gate = new Object();
        Thread[] ws = new Thread[3];
        for (int i = 0; i < ws.length; i++) {
            ws[i] = new Thread(() -> { synchronized (gate) { try { gate.wait(); woke.incrementAndGet(); } catch (InterruptedException e) {} } });
            ws[i].start();
        }
        Thread.sleep(100);
        synchronized (gate) { gate.notify(); }
        Thread.sleep(100);
        check("notify wakes one", woke.get(), 1);
        synchronized (gate) { gate.notifyAll(); }
        for (Thread t : ws) t.join();
        check("notifyAll wakes the rest", woke.get(), 3);

        // timed wait
        long t0 = System.nanoTime();
        synchronized (lock) { lock.wait(60); }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("timed wait", ms >= 40 && ms < 2000, true);

        // interrupt a waiter: it gets the monitor back before the exception
        Thread iw = new Thread(() -> {
            synchronized (lock) {
                try { lock.wait(); System.out.println("not interrupted"); }
                catch (InterruptedException e) { System.out.println("interrupted, holds " + Thread.holdsLock(lock)); }
            }
        });
        iw.start();
        Thread.sleep(80);
        iw.interrupt();
        iw.join();

        // exceptions leave the monitor
        try { synchronized (lock) { throw new IllegalStateException("x"); } } catch (IllegalStateException e) { }
        check("released after throw", Thread.holdsLock(lock), false);

        // producer / consumer
        LinkedList<Integer> queue = new LinkedList<>();
        int[] sum = {0};
        Thread consumer = new Thread(() -> {
            for (int i = 0; i < 10; i++) {
                synchronized (queue) {
                    while (queue.isEmpty()) { try { queue.wait(); } catch (InterruptedException e) { return; } }
                    sum[0] += queue.removeFirst();
                    queue.notifyAll();
                }
            }
        });
        consumer.start();
        for (int i = 1; i <= 10; i++) {
            synchronized (queue) {
                while (queue.size() >= 2) { queue.wait(); }
                queue.addLast(i);
                queue.notifyAll();
            }
        }
        consumer.join();
        check("producer consumer", sum[0], 55);
    }
}
