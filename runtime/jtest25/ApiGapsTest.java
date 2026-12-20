import java.text.*;
import java.util.*;
public class ApiGapsTest {
    static class Bad { public Bad() { throw new IllegalStateException("ctor"); } }
    public static void main(String[] args) throws Exception {
        int[][][] a = new int[2][3][1];
        String s = "" + a;
        System.out.println(s.length() > 0 && s.startsWith("[[[I@"));
        String s2 = String.valueOf((Object) a);
        System.out.println(s2.startsWith("[[[I@"));
        System.out.println(("x = " + new long[1][1]).startsWith("x = [[J@"));
        try { Bad.class.getConstructor().newInstance(); } catch (java.lang.reflect.InvocationTargetException e) { System.out.println("ITE " + e.getCause()); }
        try { new Object().notify(); } catch (IllegalMonitorStateException e) { System.out.println(e.getMessage()); }
        try { new Object().notifyAll(); } catch (IllegalMonitorStateException e) { System.out.println(e.getMessage()); }
        try { new Object().wait(1); } catch (IllegalMonitorStateException e) { System.out.println(e.getMessage()); }
        Object o = new Object(); synchronized (o) { o.notify(); o.wait(1); System.out.println("owner ok"); }
        System.out.println(Arrays.toString("abc".split("")) + "a\uD83D\uDE00b".codePoints().count() + Arrays.toString("a\uD83D\uDE00".codePoints().toArray()));
        Runtime r = Runtime.getRuntime();
        System.out.println((r.totalMemory() > 0) + " " + (r.freeMemory() <= r.totalMemory()) + (r.maxMemory() >= r.totalMemory()));
        System.out.println(System.getenv().containsKey("PATH") + " " + System.getenv().get("PATH").equals(System.getenv("PATH")));
        BreakIterator b = BreakIterator.getWordInstance(Locale.US);
        System.out.println("got " + (b != null));
        b.setText("Hi there, you.");
        System.out.println("first " + b.first());
        for (int i = 0; i < 9; i++) System.out.println(b.next());
    }
}
