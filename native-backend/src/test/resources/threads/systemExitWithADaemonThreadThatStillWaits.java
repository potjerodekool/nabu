public class Main {
    public static void main(String[] args) throws Exception {
        final Object lock = new Object();
        Thread daemon = new Thread(() -> {
            synchronized (lock) {
                while (true) {
                    try {
                        lock.wait(1);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
        daemon.setDaemon(true);
        daemon.start();
        Thread.sleep(50);
        System.out.println("leaving");
        System.exit(3);
    }
}
