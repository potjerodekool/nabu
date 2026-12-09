import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Threads that compare-and-set an AtomicReference and an AtomicBoolean (a spin lock): their VarHandle accesses find the
 * offset of the field through a cache that is filled by whichever thread comes first.
 */
public class Main {
    public static void main(String[] args) throws Exception {
        final AtomicReference<Integer> reference = new AtomicReference<>(0);
        final AtomicBoolean lock = new AtomicBoolean();
        final int[] guarded = new int[1];
        final Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(new Runnable() {
                public void run() {
                    for (int k = 0; k < 5000; k++) {
                        for (;;) {
                            final Integer current = reference.get();
                            if (reference.compareAndSet(current, current + 1)) {
                                break;
                            }
                        }
                        while (!lock.compareAndSet(false, true)) {
                            Thread.onSpinWait();
                        }
                        guarded[0]++;
                        lock.set(false);
                    }
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        System.out.println("reference " + reference.get() + " guarded " + guarded[0] + " lock " + lock.get());
    }
}
