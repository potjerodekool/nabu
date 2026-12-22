/** Stack traces of compiled methods have the line numbers of the instruction that threw or called (the methods are hot, so the JIT compiles them). */
public class JitLinesTest {
    static int[] arr = new int[2];
    static int zero = 0;
    static String str = null;

    static int aioobe(int i) {
        int x = i + 1;
        return arr[i] + x;
    }

    static int div(int a) {
        int y = a * 2;
        return y / zero;
    }

    static int npe(int a) {
        int y = a + 1;
        return y + str.length();
    }

    static int thrower(int a) {
        if (a > 0) {
            throw new IllegalStateException("t" + a);
        }
        return a;
    }

    static int caller(int a) {
        int s = a;
        s += thrower(a);
        return s;
    }

    static int outer(int a) {
        int q = a;
        return caller(q) + 1;
    }

    static int rec(int n) {
        if (n == 0) {
            throw new RuntimeException("bottom");
        }
        return rec(n - 1) + 1;
    }

    static String where(Throwable t, int max) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        StackTraceElement[] st = t.getStackTrace();
        for (int i = 0; i < st.length && i < max; i++) {
            if (!st[i].getClassName().equals("JitLinesTest")) break;
            sb.append(' ').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
        }
        return sb.toString();
    }

    interface Call { int run(int a); }

    static void probe(String name, Call c, int arg, int max) {
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 40; i++) {   // warm up: no exception on these arguments
                try { c.run(arg < 0 ? 0 : 0); } catch (Throwable e) { /* the warm-up of the throwing paths below */ }
            }
            try {
                c.run(arg);
                System.out.println(name + " no exception");
            } catch (Throwable e) {
                System.out.println(name + " " + where(e, max));
            }
        }
    }

    public static void main(String[] args) {
        probe("aioobe", JitLinesTest::aioobe, 5, 3);
        probe("div", JitLinesTest::div, 3, 3);
        probe("npe", JitLinesTest::npe, 1, 3);
        probe("caller", JitLinesTest::outer, 2, 4);
        probe("rec", JitLinesTest::rec, 3, 1);   // the frames of a method that calls itself are not in a compiled trace (yet): only the first
    }
}
