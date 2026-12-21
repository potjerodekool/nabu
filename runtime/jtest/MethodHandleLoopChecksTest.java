import java.lang.invoke.*;
import java.util.*;

/** The loop combinators refuse handles of the wrong types, with the messages of the JDK. */
public class MethodHandleLoopChecksTest {
    static int body1(int v, int i) { return v + i; }
    static int body2(int v) { return v + 1; }
    static int bodyStr(String v, int i) { return 0; }
    static void bodyV(int i) { }
    static int init0() { return 0; }
    static int initS(String s) { return 0; }
    static String initStr() { return ""; }
    static boolean pred1(int v) { return v < 3; }
    static boolean pred2(int v, int w) { return v < 3; }
    static int notPred(int v) { return 1; }
    static int iters() { return 3; }
    static String strIters() { return "x"; }
    static int itBody(int v, String s) { return v + s.length(); }
    static void itVoid(String s) { }
    static int step1(int v) { return v; }
    static long stepL(long v) { return v; }
    static String fini1(int v) { return ""; }
    static int fini2(int v) { return 0; }
    static List<String> list() { return null; }
    static Iterator<String> iter() { return null; }
    static String notIter() { return null; }
    static int itBodyInt(int v, int s) { return v; }

    interface Case { Object run() throws Throwable; }
    static void t(String name, Case c) {
        try { Object r = c.run(); System.out.println(name + ": no exception " + (r == null ? "" : r instanceof MethodHandle ? "(handle)" : "" + r)); }
        catch (Throwable e) { System.out.println(name + ": " + e.getClass().getName() + ": " + e.getMessage()); }
    }
    static MethodHandle h(String n, Class<?> r, Class<?>... p) {
        try { return MethodHandles.lookup().findStatic(MethodHandleLoopChecksTest.class, n, MethodType.methodType(r, p)); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    public static void main(String[] args) throws Throwable {
        MethodHandle b1 = h("body1", int.class, int.class, int.class), b2 = h("body2", int.class, int.class);
        MethodHandle bs = h("bodyStr", int.class, String.class, int.class), bv = h("bodyV", void.class, int.class);
        MethodHandle i0 = h("init0", int.class), is = h("initS", int.class, String.class), istr = h("initStr", String.class);
        MethodHandle p1 = h("pred1", boolean.class, int.class), p2 = h("pred2", boolean.class, int.class, int.class), np = h("notPred", int.class, int.class);
        MethodHandle it = h("iters", int.class), sit = h("strIters", String.class);

        MethodHandle st2 = h("st2", int.class), end5 = h("end5", int.class);
        t("counted4 sum", () -> (int) MethodHandles.countedLoop(st2, end5, i0, b1).invoke());
        t("counted4 start String", () -> MethodHandles.countedLoop(sit, end5, i0, b1));
        t("counted4 end String", () -> MethodHandles.countedLoop(st2, sit, i0, b1));
        t("counted4 start params", () -> MethodHandles.countedLoop(h("stP", int.class, String.class), end5, i0, b1));
        t("counted4 empty", () -> (int) MethodHandles.countedLoop(end5, st2, i0, b1).invoke());
        t("counted ok", () -> MethodHandles.countedLoop(it, i0, b1));
        t("counted iterations String", () -> MethodHandles.countedLoop(sit, i0, b1));
        t("counted void body", () -> MethodHandles.countedLoop(it, null, bv));
        t("counted body without V", () -> MethodHandles.countedLoop(it, i0, bs));
        t("counted body without counter", () -> MethodHandles.countedLoop(it, i0, b2));
        t("counted body counter String", () -> MethodHandles.countedLoop(it, i0, h("bodyIS", int.class, int.class, String.class)));
        t("counted init type", () -> MethodHandles.countedLoop(it, istr, b1));
        t("counted init params", () -> MethodHandles.countedLoop(it, is, b1));
        t("counted null body", () -> MethodHandles.countedLoop(it, i0, null));

        t("while ok", () -> MethodHandles.whileLoop(i0, p1, b2));
        t("while null pred", () -> MethodHandles.whileLoop(i0, null, b2));
        t("while body V missing", () -> MethodHandles.whileLoop(i0, p1, h("initS", int.class, String.class)));
        t("while pred not boolean", () -> MethodHandles.whileLoop(i0, np, b2));
        t("while pred params", () -> MethodHandles.whileLoop(i0, p2, b2));
        t("while init type", () -> MethodHandles.whileLoop(istr, p1, b2));
        t("while void body", () -> MethodHandles.whileLoop(null, h("pred0", boolean.class), h("bodyV0", void.class)));
        t("doWhile pred not boolean", () -> MethodHandles.doWhileLoop(i0, b2, np));
        t("doWhile ok", () -> MethodHandles.doWhileLoop(i0, b2, p1));

        t("iterated ok", () -> MethodHandles.iteratedLoop(null, i0, h("itBody", int.class, int.class, String.class)));
        t("iterated body no element", () -> MethodHandles.iteratedLoop(null, i0, b2));
        t("iterated iterator not Iterator", () -> MethodHandles.iteratedLoop(h("notIter", String.class), i0, h("itBody", int.class, int.class, String.class)));
        t("iterated iterator ok", () -> MethodHandles.iteratedLoop(h("iter", Iterator.class), i0, h("itBody", int.class, int.class, String.class)));
        t("iterated init type", () -> MethodHandles.iteratedLoop(null, istr, h("itBody", int.class, int.class, String.class)));
        t("iterated first param not Iterable", () -> MethodHandles.iteratedLoop(null, null, h("itBodyInt3", int.class, int.class, int.class, int.class)));

        // tryFinally and tableSwitch
        MethodHandle tgt = h("tgt", int.class, int.class), cl = h("clean", int.class, Throwable.class, int.class, int.class);
        t("tryFinally ok", () -> (int) MethodHandles.tryFinally(tgt, cl).invoke(5));
        t("tryFinally cleanup result", () -> (int) MethodHandles.tryFinally(h("boom", int.class, int.class), h("clean", int.class, Throwable.class, int.class, int.class)).invoke(5));
        t("tryFinally cleanup runs", () -> { MethodHandles.tryFinally(h("boomV", void.class, int.class), h("cleanV", void.class, Throwable.class, int.class)).invoke(5); return "no"; });
        t("tryFinally return types", () -> MethodHandles.tryFinally(tgt, h("initStr", String.class)));
        t("tryFinally first argument", () -> MethodHandles.tryFinally(tgt, h("cleanBad", int.class, int.class, int.class, int.class)));
        t("tryFinally second argument", () -> MethodHandles.tryFinally(tgt, h("cleanBad2", int.class, Throwable.class, String.class, int.class)));
        t("tryFinally params", () -> MethodHandles.tryFinally(tgt, h("cleanBad3", int.class, Throwable.class, int.class, String.class)));
        MethodHandle c0 = h("c0", int.class, int.class, int.class), c1 = h("c1", int.class, int.class, int.class), dd = h("dd", int.class, int.class, int.class);
        t("tableSwitch 0", () -> (int) MethodHandles.tableSwitch(dd, c0, c1).invoke(0, 9));
        t("tableSwitch 1", () -> (int) MethodHandles.tableSwitch(dd, c0, c1).invoke(1, 9));
        t("tableSwitch 7", () -> (int) MethodHandles.tableSwitch(dd, c0, c1).invoke(7, 9));
        t("tableSwitch -1", () -> (int) MethodHandles.tableSwitch(dd, c0, c1).invoke(-1, 9));
        t("tableSwitch none", () -> MethodHandles.tableSwitch(dd));
        t("tableSwitch no int", () -> MethodHandles.tableSwitch(tgt, tgt));
        t("tableSwitch types", () -> MethodHandles.tableSwitch(dd, c0, h("init0", int.class)));
        t("tableSwitch null", () -> MethodHandles.tableSwitch(dd, c0, null));

        // loop
        t("loop no clauses", () -> MethodHandles.loop());
        t("loop null clause", () -> MethodHandles.loop((MethodHandle[]) null));
        t("loop long clause", () -> MethodHandles.loop(new MethodHandle[] { i0, b2, p1, i0, i0 }));
        t("loop init step types", () -> MethodHandles.loop(new MethodHandle[] { i0, h("step1", int.class, int.class), p1 }, new MethodHandle[] { istr, h("stepL", long.class, long.class) }));
        t("loop no predicate", () -> MethodHandles.loop(new MethodHandle[] { i0, b2 }));
        t("loop pred not boolean", () -> MethodHandles.loop(new MethodHandle[] { i0, b2, np }));
        t("loop fini types", () -> MethodHandles.loop(new MethodHandle[] { i0, b2, p1, h("fini1", String.class, int.class) }, new MethodHandle[] { i0, b2, p1, h("fini2", int.class, int.class) }));
        t("loop init params", () -> MethodHandles.loop(new MethodHandle[] { is, b2, p1 }, new MethodHandle[] { h("initInt", int.class, int.class), b2 }));
        t("loop step params", () -> MethodHandles.loop(new MethodHandle[] { i0, h("itBody", int.class, int.class, String.class), p2 }));
        t("loop suffix from init", () -> MethodHandles.loop(new MethodHandle[] { is, b2, p1 }));
        t("loop ok", () -> MethodHandles.loop(new MethodHandle[] { i0, b2, p1, h("fini2", int.class, int.class) }));
    }
    static int bodyIS(int v, String s) { return 0; }
    static int initInt(int x) { return 0; }
    static int tgt(int x) { return x * 2; }
    static int boom(int x) { throw new IllegalStateException("boom " + x); }
    static void boomV(int x) { throw new IllegalStateException("boomV " + x); }
    static void cleanV(Throwable t, int x) { System.out.println("cleanup saw " + t); }
    static int clean(Throwable t, int r, int x) { return t == null ? r + x : -1; }
    static int cleanBad(int a, int b, int c) { return 0; }
    static int cleanBad2(Throwable t, String r, int x) { return 0; }
    static int cleanBad3(Throwable t, int r, String x) { return 0; }
    static int c0(int s, int x) { return 100 + s; }
    static int c1(int s, int x) { return 200 + s + x; }
    static int dd(int s, int x) { return -1000 + s; }
    static int st2() { return 2; }
    static int end5() { return 5; }
    static int stP(String s) { return 2; }
    static boolean pred0() { return false; }
    static void bodyV0() { }
    static int itBodyInt3(int v, int s, int t) { return v; }
}
