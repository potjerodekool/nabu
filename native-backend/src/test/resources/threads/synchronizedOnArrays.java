/**
 * synchronized on an array: an array has no object header to keep the monitor in. Four threads count under the monitor of
 * an int[], of a zero-length Object[] (the lock idiom) and of an array that a variable of type Object refers to; a thread
 * waits on an array and is notified.
 */
public class Main {
    private static final Object[] LOCK = new Object[0];

    public static void main(String[] args) throws Exception {
        final int[] counts = new int[2];
        final Object hidden = new byte[3];
        final int[] queue = new int[1];
        final Thread[] threads = new Thread[4];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(new Runnable() {
                public void run() {
                    for (int k = 0; k < 5000; k++) {
                        synchronized (counts) {
                            counts[0]++;
                        }
                        synchronized (LOCK) {
                            synchronized (hidden) {
                                counts[1]++;
                            }
                        }
                    }
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        // the elements of the array that was the lock are intact
        final String first = counts[0] + " " + counts[1];

        final String[] got = new String[1];
        final Thread waiter = new Thread(new Runnable() {
            public void run() {
                synchronized (queue) {
                    while (queue[0] == 0) {
                        try {
                            queue.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    got[0] = "woken " + queue[0];
                }
            }
        });
        waiter.start();
        Thread.sleep(100);
        synchronized (queue) {
            queue[0] = 7;
            queue.notifyAll();
        }
        waiter.join();
        System.out.println(first + " " + got[0] + " " + LOCK.length + " " + ((byte[]) hidden).length);
    }
}
