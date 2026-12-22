/* The frames of a trace that start in a thread: the JVM leaves the @Hidden frames out (Thread.runWith, the continuation of a virtual thread),
 * so a platform thread ends in Thread.run. A virtual thread is a VirtualThread, or a BoundVirtualThread where the runtime has no
 * continuations, so only its frames outside java.* are printed, and that no hidden frame is left. Printed without the module (java.base/). */
public class ThreadTraceTest {
    static void f(int d) {
        if (d == 0) {
            for (StackTraceElement e : new Throwable().getStackTrace())
                System.out.println("  " + e.getClassName() + "." + e.getMethodName() + (e.getFileName() != null ? ":" + e.getLineNumber() : ""));
            StackWalker.getInstance().forEach(fr -> System.out.println("  walk " + fr.getClassName() + "." + fr.getMethodName()));
        } else f(d - 1);
    }
    public static void main(String[] a) throws Exception {
        System.out.println("main:"); f(1);
        Thread t = new Thread(() -> { System.out.println("thread:"); f(1); });
        t.start(); t.join();
        Thread v = Thread.ofVirtual().unstarted(() -> {
            System.out.println("virtual:");
            boolean hidden = false;
            for (StackTraceElement e : new Throwable().getStackTrace()) {
                if (!e.getClassName().startsWith("java.") && !e.getClassName().startsWith("jdk.")) System.out.println("  " + e.getClassName() + "." + e.getMethodName() + ":" + e.getLineNumber());
                if (e.getMethodName().equals("runWith") || e.getClassName().contains("Continuation") || e.getMethodName().equals("enter0")) hidden = true;
            }
            System.out.println("  hidden frames: " + hidden);
        });
        v.start(); v.join();
    }
}
