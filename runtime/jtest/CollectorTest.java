import java.lang.ref.*;
import java.util.*;
import java.util.function.Supplier;

/* The collector under the interpreter (#74): much is allocated while values are held in the places a root can be, and
 * references follow the collector. Runs only when the runtime is built with libgc. */
public class CollectorTest {
    static List<int[]> kept = new ArrayList<>();
    static final Object lock = new Object();

    static long churn(int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            var list = new ArrayList<int[]>();
            list.add(new int[64]);
            list.add(new int[] {i});
            sum += list.get(0).length + list.get(1)[0] % 7;
        }
        return sum;
    }

    static WeakReference<Object> weak() { return new WeakReference<>(new byte[1 << 16]); }
    static void fill(List<PhantomReference<Object>> phantoms, Map<Object, String> map, ReferenceQueue<Object> queue) {
        for (int i = 0; i < 20; i++) {
            phantoms.add(new PhantomReference<>(new Object(), queue));
            map.put(new Object(), "x");
        }
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 100; i++) kept.add(new int[] {i, i * i});
        int[] local = {1, 2, 3};
        String[] texts = {"a" + local[0], "b" + local[1]};
        Supplier<String> captured = () -> texts[0] + texts[1] + local.length;
        var map = new HashMap<String, List<Integer>>();
        for (int i = 0; i < 50; i++) map.put("k" + i, new ArrayList<>(List.of(i, i + 1)));
        var results = new long[3];
        var threads = new ArrayList<Thread>();
        for (int t = 0; t < 3; t++) {
            int id = t;
            var thread = new Thread(() -> {
                var own = new int[] {id, id + 1};
                long sum = churn(20_000);
                synchronized (lock) { results[own[0]] = sum + own[1]; }
            });
            threads.add(thread);
            thread.start();
        }
        System.out.println(churn(300_000));
        for (var thread : threads) thread.join();
        System.out.println(Arrays.toString(results));
        System.gc();
        long check = 0;
        for (int[] pair : kept) check += pair[1] - pair[0] * pair[0] + pair[0];
        System.out.println(check + " " + captured.get() + " " + map.get("k42"));

        var w = weak();
        var queue = new ReferenceQueue<Object>();
        var phantoms = new ArrayList<PhantomReference<Object>>();
        var weakMap = new WeakHashMap<Object, String>();
        fill(phantoms, weakMap, queue);
        var soft = new SoftReference<>(new int[] {5});
        var strongKey = new Object();
        weakMap.put(strongKey, "kept");
        for (int i = 0; i < 4; i++) System.gc();
        // a conservative collector may see an old reference on a stack: a few may stay
        System.out.println("weak cleared " + (w.get() == null));
        System.out.println("queued " + (queue.remove(2000) != null));
        System.out.println("map expunged " + (weakMap.size() < 5) + " " + weakMap.get(strongKey));
        System.out.println("soft kept " + soft.get()[0]);
        var cleared = new WeakReference<Object>(new Object(), new ReferenceQueue<>());
        cleared.clear();
        System.out.println(cleared.get() + " " + cleared.enqueue() + " " + cleared.enqueue());
    }
}
