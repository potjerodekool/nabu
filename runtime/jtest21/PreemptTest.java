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
        // the toString, equals and hashCode that a native calls (a concatenation, valueOf, a builder, format, Objects.equals, a hashed key)
        run("concat", () -> { String s = "a" + new Spins(); });
        run("valueOf", () -> String.valueOf(new Spins()));
        run("append", () -> new StringBuilder().append(new Spins()));
        run("format", () -> String.format("%s", new Spins()));
        run("listToString", () -> List.of(new Spins()).toString());
        run("objectsEquals", () -> Objects.equals(new Spins(), new Spins()));
        run("hashKey", () -> new HashMap<Object, Object>().put(new Spins(), 1));
        run("clinit", () -> System.out.println(SlowInit.V));   // a <clinit> that spins: preempted, the flag is set by main
        {   // a class that is being initialized by one thread is waited for by the others (JLS 12.4.2)
            int[] seen = new int[2];
            Thread[] ts = new Thread[2];
            for (int i = 0; i < 2; i++) { int k = i; ts[i] = new Thread(() -> seen[k] = RaceInit.X); }
            for (Thread x : ts) x.start();
            for (Thread x : ts) x.join();
            System.out.println("race " + seen[0] + " " + seen[1]);
        }
        ExecutorService ex = Executors.newFixedThreadPool(2, r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });
        flag = false;
        Future<?> f = ex.submit(PreemptTest::spin);
        Thread.sleep(50); flag = true;
        try { f.get(5, TimeUnit.SECONDS); System.out.println("executor ok"); } catch (TimeoutException e) { System.out.println("executor STUCK"); }
        ex.shutdownNow();
    }
    static class Spins { public String toString() { spin(); return "x"; } public boolean equals(Object o) { spin(); return true; } public int hashCode() { spin(); return 1; } }
    static class SlowInit { static final int V; static { spin(); V = 42; } }
    static class RaceInit { static int X; static { for (int i = 0; i < 300000; i++) X += 1; X = 7; } }
}
