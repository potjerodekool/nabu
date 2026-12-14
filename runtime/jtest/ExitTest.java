/** System.exit: output is flushed, shutdown hooks run, the exit code is the one given, a running thread does not keep the process. */
public class ExitTest {
    public static void main(String[] a) throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("hook")));
        Thread t = new Thread(() -> { try { Thread.sleep(60000); } catch (InterruptedException e) { } });
        t.start();
        System.out.println("before");
        System.exit(3);
        System.out.println("not reached");
    }
}
