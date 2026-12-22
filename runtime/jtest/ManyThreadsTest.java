import java.util.*;
import java.util.concurrent.atomic.*;
/** 300 threads started in a row, their objects kept in a list: with the collector, on Windows one run in a hundred used to make every object an array (see docs). */
public class ManyThreadsTest {
    public static void main(String[] a) throws Throwable {
        AtomicLong sum = new AtomicLong();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 300; i++) { final int k = i; ts.add(new Thread(() -> { { int z = 0; for (int q = 0; q < 2000; q++) z += q; if (z == 1) System.out.print(""); } sum.addAndGet(k); })); }
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        System.out.println("sum " + sum.get());
    }
}
