/** Recursion that ends in a StackOverflowError, which can be caught; deep recursion that does not. */
public class StackOverflowTest {
    static int depth;
    static void down() { depth++; down(); }
    static int sum(int n) { return n == 0 ? 0 : 1 + sum(n - 1); }
    boolean even(int n) { return n == 0 || odd(n - 1); }
    boolean odd(int n) { return n != 0 && even(n - 1); }

    static void run() {
        depth = 0;
        try { down(); } catch (StackOverflowError e) { System.out.println("caught " + (depth > 1000) + " " + e.getClass().getSimpleName()); }
        try { new StackOverflowTest().even(Integer.MAX_VALUE); } catch (StackOverflowError e) { System.out.println("caught mutual"); }
        System.out.println(sum(2000));
    }

    public static void main(String[] args) throws Exception {
        for (int d : new int[] {1000, 5000}) System.out.println(sum(d));
        run();
        Thread t = new Thread(StackOverflowTest::run);
        t.start();
        t.join();
    }
}
