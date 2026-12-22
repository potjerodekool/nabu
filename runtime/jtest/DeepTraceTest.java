/** The stack trace keeps up to 1024 frames, as the JVM: deep recursion, interpreted and compiled. */
public class DeepTraceTest {
    static int depth(int n) { if (n == 0) throw new RuntimeException("bottom"); return depth(n - 1) + 1; }
    public static void main(String[] a) throws Exception {
        Thread t = new Thread(DeepTraceTest::run);   // a thread: the stack of the main thread of Windows is small
        t.start(); t.join();
    }
    static void run() {
        for (int d : new int[] { 1500, 5000 }) {
            for (int round = 0; round < 3; round++) {
                try { depth(d); } catch (RuntimeException e) {
                    StackTraceElement[] st = e.getStackTrace();
                    System.out.println("depth " + d + " frames " + st.length + " first " + st[0].getMethodName() + ":" + st[0].getLineNumber());
                }
            }
        }
        try { rec(1); } catch (StackOverflowError e) { System.out.println("SOE frames " + e.getStackTrace().length); }
    }
    static int rec(int n) { return rec(n + 1) + 1; }
}
