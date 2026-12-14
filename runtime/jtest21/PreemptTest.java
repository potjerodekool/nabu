import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.security.*;

/** A thread that spins must give the others their turn, wherever it runs: plain, in doPrivileged, in a lambda called by a native
 *  (forEach, sort comparator, reflection), in an executor and in a parallel stream. */
public class PreemptTest {
    static volatile boolean flag;
    static void spin() { long n = 0; while (!flag) n++; }

    static void run(String name, Runnable spinner) throws Exception {
        flag = false;
        Thread t = new Thread(spinner);
        t.setDaemon(true);
        t.start();
        Thread.sleep(50);
        flag = true;
        t.join(5000);
        System.out.println(name + " " + (t.isAlive() ? "STUCK" : "ok"));
    }

    public static void main(String[] a) throws Exception {
        run("plain", PreemptTest::spin);
        run("doPrivileged", () -> AccessController.doPrivileged((PrivilegedAction<Void>) () -> { spin(); return null; }));
        run("forEach", () -> List.of(1).forEach(x -> spin()));
        run("sort", () -> { List<Integer> l = new ArrayList<>(List.of(2, 1)); l.sort((x, y) -> { spin(); return x - y; }); });
        run("reflection", () -> { try { PreemptTest.class.getDeclaredMethod("spin").invoke(null); } catch (Exception e) { throw new RuntimeException(e); } });
        run("stream", () -> List.of(1, 2).stream().map(x -> { spin(); return x; }).forEach(x -> {}));
        run("synchronized", () -> { synchronized (PreemptTest.class) { spin(); } });
        run("computation", () -> { long s = 0; for (long i = 0; i < 3_000_000_000L && !flag; i++) s += i; });
        ExecutorService ex = Executors.newFixedThreadPool(2, r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });
        flag = false;
        Future<?> f = ex.submit(PreemptTest::spin);
        Thread.sleep(50); flag = true;
        try { f.get(5, TimeUnit.SECONDS); System.out.println("executor ok"); } catch (TimeoutException e) { System.out.println("executor STUCK"); }
        ex.shutdownNow();
    }
}
