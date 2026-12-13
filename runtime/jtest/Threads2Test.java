import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;

/** Threads, the second part: the main thread, interrupt, getState, park, ThreadLocal, locks and conditions, queues and executors. */
public class Threads2Test {
    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    public static void main(String[] args) throws Exception {
        Thread main = Thread.currentThread();
        check("main name", main.getName(), "main");
        check("main priority", main.getPriority(), 5);

        Thread t = new Thread(() -> {});
        check("state new", t.getState().toString(), "NEW");
        t.start(); t.join();
        check("state terminated", t.getState().toString(), "TERMINATED");

        Thread sleeper = new Thread(() -> {
            try { Thread.sleep(5000); System.out.println("not interrupted"); }
            catch (InterruptedException e) { System.out.println("sleep interrupted"); }
        });
        sleeper.start();
        Thread.sleep(150);
        check("state sleeping", sleeper.getState().toString(), "TIMED_WAITING");
        sleeper.interrupt();
        sleeper.join();

        Thread spinner = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) Thread.yield();
            System.out.println("flag seen " + Thread.interrupted() + " " + Thread.currentThread().isInterrupted());
        });
        spinner.start();
        Thread.sleep(30);
        spinner.interrupt();
        spinner.join();

        Thread.currentThread().interrupt();
        try { Thread.sleep(10); System.out.println("FAIL not interrupted"); } catch (InterruptedException e) { System.out.println("main interrupted, flag " + Thread.currentThread().isInterrupted()); }

        Thread waiter = new Thread(() -> LockSupport.park());
        waiter.start();
        Thread.sleep(150);
        check("state parked", waiter.getState().toString(), "WAITING");
        LockSupport.unpark(waiter);
        waiter.join();
        long t0 = System.nanoTime();
        LockSupport.parkNanos(20_000_000L);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        check("parkNanos", ms < 1000, true);

        ThreadLocal<Integer> tl = ThreadLocal.withInitial(() -> 1);
        tl.set(5);
        int[] seen = {0};
        Thread other = new Thread(() -> seen[0] = tl.get());
        other.start(); other.join();
        check("thread local", tl.get() + "|" + seen[0], "5|1");

        ReentrantLock lock = new ReentrantLock();
        Condition ready = lock.newCondition();
        boolean[] flag = {false};
        new Thread(() -> { lock.lock(); try { flag[0] = true; ready.signalAll(); } finally { lock.unlock(); } }).start();
        lock.lock();
        try { while (!flag[0]) ready.await(); } finally { lock.unlock(); }
        check("condition", flag[0], true);

        BlockingQueue<Integer> q = new LinkedBlockingQueue<>();
        new Thread(() -> { try { Thread.sleep(20); q.put(9); } catch (InterruptedException e) {} }).start();
        check("queue take", q.take(), 9);

        CountDownLatch latch = new CountDownLatch(2);
        for (int i = 0; i < 2; i++) new Thread(latch::countDown).start();
        latch.await();
        check("latch", latch.getCount(), 0L);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) { final int n = i; futures.add(pool.submit(() -> n * n)); }
        int sum = 0;
        for (Future<Integer> f : futures) sum += f.get();
        check("pool sum", sum, 55);
        AtomicInteger counter = new AtomicInteger();
        List<Callable<Integer>> jobs = new ArrayList<>();
        for (int i = 0; i < 4; i++) jobs.add(counter::incrementAndGet);
        pool.invokeAll(jobs);
        check("invokeAll", counter.get(), 4);
        pool.shutdown();
        check("terminated", pool.awaitTermination(5, TimeUnit.SECONDS), true);

        ExecutorService one = Executors.newSingleThreadExecutor();
        Future<?> sleepy = one.submit(() -> {
            try { Thread.sleep(5000); } catch (InterruptedException e) { System.out.println("task interrupted"); }
        });
        Thread.sleep(50);
        sleepy.cancel(true);
        Thread.sleep(50);
        one.shutdownNow();
        check("cancelled", sleepy.isCancelled(), true);

        ScheduledExecutorService timer = Executors.newScheduledThreadPool(1);
        ScheduledFuture<Integer> later = timer.schedule(() -> 3, 30, TimeUnit.MILLISECONDS);
        check("scheduled", later.get(), 3);
        timer.shutdown();

        FutureTask<String> task = new FutureTask<>(() -> "done");
        new Thread(task).start();
        check("future task", task.get(), "done");
    }
}
