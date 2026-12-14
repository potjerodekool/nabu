public class Main {
    public static void main(String[] args) throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() {
                System.out.println("hook");
            }
        }));
        Thread sleeper = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(60000);
                } catch (InterruptedException e) {
                    System.out.println("interrupted");
                }
            }
        });
        sleeper.start();
        System.out.println("before");
        System.exit(3);
        System.out.println("not reached");
    }
}
