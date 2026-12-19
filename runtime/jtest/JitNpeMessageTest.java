public class JitNpeMessageTest {
    static final class Box { String name; int[] data; Box next; void touch() {} }
    static String field(Box b) { return b.name; }
    static void store(Box b) { b.name = "x"; }
    static int call(String s) { return s.length(); }
    static void virtual(Box b) { b.next.touch(); }
    static int length(Box b) { return b.data.length; }
    static int element(int[] a) { return a[0]; }
    static void put(Object[] a) { a[0] = null; }
    static void raise(RuntimeException e) { throw e; }
    static int run(int i, boolean bad) {
        Box b = bad ? null : new Box();
        Box full = new Box();
        full.next = new Box();
        full.data = new int[1];
        switch (i) {
            case 0: return String.valueOf(field(b)).length();
            case 1: store(b); return 0;
            case 2: return call(bad ? null : "a");
            case 3: virtual(bad ? new Box() : full); return 0;
            case 4: return length(bad ? new Box() : full);
            case 5: return element(bad ? null : full.data);
            case 6: put(bad ? null : new Object[1]); return 0;
            default: if (bad) raise(null); return 0;
        }
    }
    public static void main(String[] args) {
        for (int i = 0; i < 8; i++) {
            for (int k = 0; k < 50; k++) run(i, false);
            try { run(i, true); System.out.println("none"); }
            catch (NullPointerException e) { System.out.println(e.getMessage()); }
        }
    }
}
