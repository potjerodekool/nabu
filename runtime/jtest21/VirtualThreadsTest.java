import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
public class VirtualThreadsTest {
    static int depth(int n) { return n == 0 ? 0 : 1 + depth(n - 1); }
    static final Object lock = new Object();
    static int shared;
    public static void main(String[] a) throws Throwable {
        // many virtual threads that park
        AtomicLong sum = new AtomicLong();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 300; i++) { final int k = i; ts.add(Thread.ofVirtual().unstarted(() -> { try { Thread.sleep(50); } catch (InterruptedException e) {} sum.addAndGet(k); })); }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        System.out.println("sum " + sum.get());
        // interrupt a sleeping virtual thread
        Thread s = Thread.ofVirtual().start(() -> { try { Thread.sleep(60000); System.out.println("no"); } catch (InterruptedException e) { System.out.println("interrupted " + Thread.currentThread().isInterrupted()); } });
        Thread.sleep(100); s.interrupt(); s.join();
        // locks and conditions
        ReentrantLock rl = new ReentrantLock(); Condition c = rl.newCondition(); boolean[] ready = {false};
        Thread w = Thread.ofVirtual().start(() -> { rl.lock(); try { while (!ready[0]) c.awaitUninterruptibly(); System.out.println("woken"); } finally { rl.unlock(); } });
        Thread.sleep(50); rl.lock(); try { ready[0] = true; c.signalAll(); } finally { rl.unlock(); } w.join();
        // synchronized and wait/notify (pins)
        Thread[] sy = new Thread[50];
        for (int i = 0; i < sy.length; i++) sy[i] = Thread.ofVirtual().start(() -> { for (int j = 0; j < 100; j++) synchronized (lock) { shared++; } });
        for (Thread t : sy) t.join();
        System.out.println("shared " + shared);
        Thread wn = Thread.ofVirtual().start(() -> { synchronized (lock) { try { lock.wait(); System.out.println("notified"); } catch (InterruptedException e) {} } });
        Thread.sleep(100); synchronized (lock) { lock.notifyAll(); } wn.join();
        // recursion, exceptions, thread locals, stack traces
        Thread d = Thread.ofVirtual().start(() -> System.out.println("depth " + depth(500)));
        d.join();
        ThreadLocal<String> tl = ThreadLocal.withInitial(() -> "init");
        Thread tt = Thread.ofVirtual().start(() -> { tl.set("v"); try { Thread.sleep(10); } catch (InterruptedException e) {} System.out.println("tl " + tl.get() + " " + Thread.currentThread().getName().isEmpty()); });
        tt.join(); System.out.println("main tl " + tl.get());
        Thread ex = Thread.ofVirtual().uncaughtExceptionHandler((t, e) -> System.out.println("uncaught " + e.getMessage())).start(() -> { throw new IllegalStateException("boom"); });
        ex.join();
        Thread ct = Thread.ofVirtual().start(() -> { try { Thread.sleep(10); throw new RuntimeException("x"); } catch (Exception e) { System.out.println("caught " + e.getMessage() + " " + (e.getStackTrace().length > 0)); } });
        ct.join();
        // executor with results and exceptions
        try (var ex2 = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> f = ex2.submit(() -> { Thread.sleep(10); return "done"; });
            Future<String> g = ex2.submit(() -> { throw new Exception("failed"); });
            System.out.println(f.get());
            try { g.get(); } catch (ExecutionException e) { System.out.println("EE " + e.getCause().getMessage()); }
        }
        // getState, isAlive
        Thread st = Thread.ofVirtual().unstarted(() -> {});
        System.out.println(st.getState() + " " + st.isAlive());
        st.start(); st.join();
        System.out.println(st.getState() + " " + st.isAlive());
        CompletableFuture<Integer> cf = CompletableFuture.supplyAsync(() -> 21, Executors.newVirtualThreadPerTaskExecutor()).thenApply(x -> x * 2);
        System.out.println(cf.get());
    }
}
