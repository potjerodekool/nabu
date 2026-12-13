import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

/** ForkJoinPool and what is built on it: tasks, CompletableFuture, parallel streams, the work-stealing executor. */
public class ForkJoinTest {
    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    static class Sum extends RecursiveTask<Long> {
        final int lo, hi;
        Sum(int lo, int hi) { this.lo = lo; this.hi = hi; }
        protected Long compute() {
            if (hi - lo < 200) { long s = 0; for (int i = lo; i < hi; i++) s += i; return s; }
            int mid = (lo + hi) >>> 1;
            Sum left = new Sum(lo, mid), right = new Sum(mid, hi);
            left.fork();
            return right.compute() + left.join();
        }
    }

    static class Fill extends RecursiveAction {
        final int[] a; final int lo, hi;
        Fill(int[] a, int lo, int hi) { this.a = a; this.lo = lo; this.hi = hi; }
        protected void compute() {
            if (hi - lo < 100) { for (int i = lo; i < hi; i++) a[i] = i * 2; return; }
            int mid = (lo + hi) >>> 1;
            invokeAll(new Fill(a, lo, mid), new Fill(a, mid, hi));
        }
    }

    public static void main(String[] args) throws Exception {
        ForkJoinPool pool = new ForkJoinPool(3);
        check("recursive task", pool.invoke(new Sum(0, 20000)), 199990000L);
        int[] filled = new int[1000];
        pool.invoke(new Fill(filled, 0, filled.length));
        check("recursive action", filled[999] + "|" + filled[500], "1998|1000");
        check("submit", pool.submit(() -> 6 * 7).get(), 42);
        pool.shutdown();
        check("pool terminated", pool.awaitTermination(5, TimeUnit.SECONDS), true);

        check("common pool", ForkJoinPool.commonPool().submit(() -> "x").get(), "x");

        CompletableFuture<Integer> f = CompletableFuture.supplyAsync(() -> 5).thenApply(x -> x * 2);
        check("supplyAsync", f.get(), 10);
        check("combine", CompletableFuture.supplyAsync(() -> "a").thenCombine(CompletableFuture.supplyAsync(() -> "b"), (x, y) -> x + y).join(), "ab");
        check("compose", CompletableFuture.supplyAsync(() -> 3).thenCompose(x -> CompletableFuture.supplyAsync(() -> x + 1)).join(), 4);
        CompletableFuture<Integer> failing = CompletableFuture.supplyAsync(() -> { if (true) throw new IllegalStateException("boom"); return 1; });
        check("exceptionally", failing.exceptionally(e -> -1).join(), -1);
        check("handle", failing.handle((v, e) -> e == null ? "value" : e.getClass().getSimpleName()).join(), "CompletionException");
        List<CompletableFuture<Integer>> parts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) { final int n = i; parts.add(CompletableFuture.supplyAsync(() -> n * n)); }
        CompletableFuture.allOf(parts.toArray(new CompletableFuture[0])).join();
        check("allOf", parts.stream().mapToInt(CompletableFuture::join).sum(), 55);
        CompletableFuture<String> manual = new CompletableFuture<>();
        new Thread(() -> manual.complete("late")).start();
        check("complete from a thread", manual.get(), "late");
        AtomicInteger ran = new AtomicInteger();
        CompletableFuture.runAsync(ran::incrementAndGet).thenRun(ran::incrementAndGet).join();
        check("runAsync", ran.get(), 2);

        check("parallel sum", IntStream.range(0, 5000).parallel().sum(), 12497500);
        check("parallel collect", IntStream.range(0, 100).boxed().parallel().map(i -> i * 2).collect(Collectors.toList()).size(), 100);
        check("parallel order", IntStream.range(0, 50).boxed().parallel().map(String::valueOf).collect(Collectors.joining(",")).length(), 139);
        check("parallel reduce", Stream.of(1, 2, 3, 4, 5, 6, 7, 8).parallel().reduce(0, Integer::sum), 36);
        check("parallel filter", LongStream.rangeClosed(1, 1000).parallel().filter(n -> n % 7 == 0).count(), 142L);
        List<Integer> sync = Collections.synchronizedList(new ArrayList<>());
        IntStream.range(0, 100).parallel().forEach(sync::add);
        check("parallel forEach", sync.size(), 100);

        ExecutorService stealing = Executors.newWorkStealingPool(2);
        check("work stealing", stealing.submit(() -> "ws").get(), "ws");
        stealing.shutdown();
    }
}
