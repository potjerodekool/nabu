/** A thread is a daemon when the thread that makes it is one; a virtual thread always is. */
public class Main {
    static String make() {
        return String.valueOf(new Thread(new Runnable() {
            public void run() {
            }
        }).isDaemon());
    }

    static String from(Thread.Builder builder) throws Exception {
        final String[] result = new String[1];
        final Thread maker = builder.unstarted(new Runnable() {
            public void run() {
                result[0] = make();
            }
        });
        maker.start();
        maker.join();
        return result[0];
    }

    public static void main(String[] args) throws Exception {
        System.out.println("main " + make());
        System.out.println("daemon " + from(Thread.ofPlatform().daemon(true)));
        System.out.println("platform " + from(Thread.ofPlatform().daemon(false)));
        System.out.println("virtual " + from(Thread.ofVirtual()));
    }
}
