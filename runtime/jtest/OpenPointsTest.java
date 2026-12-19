import java.util.*;
import java.lang.invoke.*;

public class OpenPointsTest {
    interface I { String f(); }
    static void t(String name, Runnable r) {
        try { r.run(); System.out.println(name + ": no exception"); }
        catch (Throwable e) { System.out.println(name + ": " + e.getClass().getSimpleName()); }
    }
    static void nullIface() { I i = null; i.f(); }
    static void a() { b(); }
    static void b() { c(); }
    static void c() { throw new IllegalStateException("deep"); }
    static void wrap() { try { a(); } catch (Exception e) { throw new RuntimeException("w", e); } }
    static void outer() { wrap(); }
    public static void main(String[] args) throws Throwable {
        t("iface", OpenPointsTest::nullIface);
        t("requireNonNull", () -> Objects.requireNonNull(null));
        t("requireNonNullMsg", () -> Objects.requireNonNull(null, "boom"));
        t("listOf", () -> List.of((Object) null));
        t("listOf2", () -> List.of("a", null));
        t("optionalOf", () -> Optional.of(null));
        t("arraycopyNull", () -> System.arraycopy(null, 0, new int[1], 0, 1));
        t("mapOf", () -> Map.of("a", null));
        t("sync", () -> { Object o = null; synchronized (o) { System.out.print(""); } });
        t("strToInt", () -> { Object o = "x"; Integer i = (Integer) o; System.out.println(i); });
        t("intToStr", () -> { Object o = 1; String s = (String) o; System.out.println(s); });
        t("aiobeAsIoobe", () -> { try { int[] a = new int[1]; a[2] = 1; } catch (IndexOutOfBoundsException e) { System.out.print("caught "); throw e; } });
        System.out.println(Arrays.deepToString(new Object[][] {{1, 2}, {"a"}}));
        System.out.println(Map.entry("k", 1));
        enum E { A, B }
        System.out.println(Arrays.toString(E.values()));
        t("ase", () -> { Object[] a = new String[1]; a[0] = 1; });
        System.out.println(Character.getType('A') + " " + Character.getType('1') + " " + Character.toTitleCase('a') + " " + Character.isTitleCase('\u01C5'));
        System.out.println(Arrays.toString("a\u00e9\ud83d\ude00".getBytes("UTF-32")));
        try {
            Runnable rr = () -> {};
            Runnable p = MethodHandleProxies.asInterfaceInstance(Runnable.class, MethodHandles.lookup().findStatic(OpenPointsTest.class, "nullIface", MethodType.methodType(void.class)));
            System.out.println(MethodHandleProxies.isWrapperInstance(p) + " " + MethodHandleProxies.isWrapperInstance(rr) + " " + (MethodHandleProxies.wrapperInstanceType(p) == Runnable.class));
            System.out.println(MethodHandleProxies.wrapperInstanceTarget(p).type());
        } catch (Throwable e) { System.out.println("proxies: " + e.getClass().getSimpleName()); }
        try { try { throw new IllegalStateException("inner"); } catch (Exception e) { throw new RuntimeException("outer", e); } }
        catch (Exception e) { e.printStackTrace(System.out); }
        try { outer(); } catch (Exception e) { e.printStackTrace(System.out); }
        try { try { a(); } finally { } } catch (Exception e) { Exception s = new Exception("s"); s.addSuppressed(e); s.printStackTrace(System.out); }
        String t = "a\u00e9\ud83d\ude00";
        for (String cs : new String[] {"UTF-32", "UTF-32BE", "UTF-32LE"}) {
            byte[] x = t.getBytes(cs);
            System.out.println(Arrays.toString(x) + " " + new String(x, cs).equals(t));
        }
        "stra\u00dfe \ufb01 \u0390 \u1fb7".toUpperCase().chars().forEach(ch -> System.out.print(ch + " "));
        System.out.println("\u0130\u03a3".toLowerCase().length() + " " + Character.getType(0x1F600) + " " + Character.getType(' ') + " " + (int) Character.toTitleCase('\u01C6'));
        int[] q = {1}; Object o = q;
        System.out.println(o.equals(new int[] {1}) + " " + o.equals(q) + " " + new HashSet<>(List.of(q)).contains(q));
        Object[] ia = {1, 2}, sa = {"a"};
        Object[][] both = {ia, sa};
        Set<Object> set = new HashSet<>();
        set.add(both);
        System.out.println(set.contains(ia) + " " + ia.equals(both) + " " + Arrays.deepToString(both) + " " + Arrays.deepToString(new Object[][] {{1, 2}}));
    }
}
