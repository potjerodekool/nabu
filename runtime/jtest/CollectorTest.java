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

    static final List<String> keptStrings = new ArrayList<>();
    static final List<StringBuilder> keptBuilders = new ArrayList<>();
    static final List<Supplier<Integer>> keptLambdas = new ArrayList<>();

    /* strings, builders and lambdas: most are garbage at once, every 1000th is kept */
    static long text(int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            String s = "item" + i;
            var sb = new StringBuilder();
            sb.append(i).append('-').append(s).append(i * 0.5).append(true);
            int k = i;
            Supplier<Integer> sup = () -> s.length() + k;
            sum += sb.length() + sup.get() + String.valueOf(i).length();
            if (i % 1000 == 0) { keptStrings.add(s); keptBuilders.add(sb); keptLambdas.add(sup); }
        }
        return sum;
    }

    static void weak(List<WeakReference<Object>> weaks) {
        for (int i = 0; i < 20; i++) weaks.add(new WeakReference<>(new byte[1 << 16]));
    }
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

        System.out.println(text(200_000));
        System.gc();
        System.out.println(text(5_000));
        long kept = 0;
        for (int i = 0; i < keptStrings.size(); i++) kept += keptStrings.get(i).length() + keptBuilders.get(i).toString().length() + keptLambdas.get(i).get();
        System.out.println(keptStrings.size() + " " + kept + " " + keptBuilders.get(3) + " " + keptStrings.get(7));

        // arrays of references made by reflection and stack traces keep what they hold
        Object[] made = (Object[]) java.lang.reflect.Array.newInstance(String.class, 50);
        for (int i = 0; i < made.length; i++) made[i] = "value" + i;
        churn(50_000);
        System.gc();
        StackTraceElement[] trace = new Throwable().getStackTrace();
        churn(50_000);
        System.gc();
        System.out.println(made[49] + " " + made.length + " " + trace[0].getMethodName() + " " + new Throwable().getStackTrace()[0].equals(trace[0]));

        var weaks = new ArrayList<WeakReference<Object>>();
        weak(weaks);
        var queue = new ReferenceQueue<Object>();
        var phantoms = new ArrayList<PhantomReference<Object>>();
        var weakMap = new WeakHashMap<Object, String>();
        fill(phantoms, weakMap, queue);
        var soft = new SoftReference<>(new int[] {5});
        var strongKey = new Object();
        weakMap.put(strongKey, "kept");
        for (int i = 0; i < 4; i++) System.gc();
        // a conservative collector may see an old reference on a stack: a few may stay
        System.out.println("weak cleared " + (weaks.stream().filter(w -> w.get() == null).count() > 15));
        System.out.println("queued " + (queue.remove(2000) != null));
        System.out.println("map expunged " + (weakMap.size() < 5) + " " + weakMap.get(strongKey));
        System.out.println("soft kept " + soft.get()[0]);
        var cleared = new WeakReference<Object>(new Object(), new ReferenceQueue<>());
        cleared.clear();
        System.out.println(cleared.get() + " " + cleared.enqueue() + " " + cleared.enqueue());
    }
}
