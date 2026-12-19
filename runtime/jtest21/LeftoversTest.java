import java.lang.invoke.*;
import java.nio.*;
import java.util.*;
import static java.lang.invoke.MethodType.methodType;

// loop types, local enum messages, Normalizer, view buffers, null in StringBuilder and String.join, against java
public class LeftoversTest {
static class PartZ14 {
    static int step(int i, int n) { return i + 1; }
    static boolean pred(int i, int n) { return i < n; }
    static long wrong(long x) { return x; }
    static boolean yes() { return true; }
    static void t(String what, java.util.concurrent.Callable<Object> c) {
        try { System.out.println(what + " = " + c.call()); }
        catch (Throwable e) { System.out.println(what + " ! " + e.getClass().getSimpleName() + ": " + e.getMessage()); }
    }
    public static void run(String[] args) {
        var l = MethodHandles.lookup();
        t("loop", () -> {
            var st = l.findStatic(PartZ14.class, "step", methodType(int.class, int.class, int.class));
            var pr = l.findStatic(PartZ14.class, "pred", methodType(boolean.class, int.class, int.class));
            var h = MethodHandles.loop(new MethodHandle[] {null, st, pr, MethodHandles.identity(int.class)});
            return h.type();
        });
        t("loop wrong step", () -> MethodHandles.loop(new MethodHandle[] {null, l.findStatic(PartZ14.class, "wrong", methodType(long.class, long.class))}, new MethodHandle[] {MethodHandles.zero(int.class), null, l.findStatic(PartZ14.class, "yes", methodType(boolean.class))}).type());
        t("loop no pred", () -> MethodHandles.loop(new MethodHandle[] {MethodHandles.zero(int.class)}));
        t("local enum", () -> { enum C { R, G } return C.valueOf("X"); });
        t("local enum ok", () -> { enum C { R, G } return C.valueOf("G") + " " + EnumSet.allOf(C.class); });
        t("base64", () -> Base64.getEncoder().encodeToString("héllo €".getBytes("UTF-8")));
        t("concat", () -> "a".repeat(3).concat("é€") + String.join("-", "x", "ÿ") + "Σ".toLowerCase() + new StringBuilder("né€").reverse());
        t("messagedigest", () -> Arrays.toString(java.security.MessageDigest.getInstance("MD5").digest("é€".getBytes("UTF-8"))));
        t("chars", () -> "é€x".chars().sum() + " " + "é€x".codePointCount(0, 3) + " " + "é€x".indexOf('x') + " " + "Aé".compareTo("Aè"));
        t("scanner", () -> { var s = new Scanner("12 é 3,5"); return s.nextInt() + s.next() + s.next(); });
        t("intern", () -> new String("é€").intern() == "é€");
        t("text", () -> java.text.Normalizer.normalize("é", java.text.Normalizer.Form.NFD).length() + " " + java.net.URLEncoder.encode("é €&", "UTF-8") + " " + String.valueOf(new char[] {'é'}).hashCode());
    }
}
static class PartZ15 {
    public static void run(String[] args) {
        byte[] b = new byte[32]; for (int i = 0; i < 32; i++) b[i] = (byte) (i + 1);
        for (var o : new ByteOrder[] {ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            var bb = ByteBuffer.wrap(b).order(o);
            char[] c = new char[4]; bb.asCharBuffer().get(c);
            short[] s = new short[4]; bb.asShortBuffer().get(s);
            int[] in = new int[4]; bb.asIntBuffer().get(in);
            long[] l = new long[2]; bb.asLongBuffer().get(l);
            char[] c2 = new char[2]; bb.position(4); bb.asCharBuffer().get(c2); bb.position(0);
            System.out.println(Arrays.toString(new int[] {c[0], c[1], c[3], c2[0]}) + Arrays.toString(s) + Arrays.toString(in) + Arrays.toString(l));
            var out = ByteBuffer.allocate(16).order(o); out.asIntBuffer().put(in); out.position(8); out.asCharBuffer().put(c, 0, 2);
            System.out.println(Arrays.toString(out.array()) + bb.getChar(2) + 0 + " " + bb.getInt(1) + " " + bb.getLong(3) + " " + bb.asCharBuffer().get(1) + 0);
        }
    }
}
static class PartZ18 {
    public static void run(String[] args) {
        enum C { R }
        System.out.println(C.class.getCanonicalName());
        System.out.println(C.class.getCanonicalName());
        try { C.valueOf("X"); } catch (Exception e) { System.out.println(e.getMessage()); }
        enum E { R }
        try { E.valueOf("Y"); } catch (Exception e) { System.out.println(e.getMessage()); }
        System.out.println("No " + E.class.getCanonicalName() + "." + "z");
    }
}
static class PartZ19 {
    public static void run(String[] args) {
        String s = null; Object o = null; CharSequence c = null; StringBuilder n = null; StringBuffer m = null;
        System.out.println("1" + new StringBuilder("a").append(s));
        System.out.println("2" + new StringBuilder("a").append(o));
        System.out.println("3" + new StringBuilder("a").append(c));
        System.out.println("4" + new StringBuilder("a").append(n));
        System.out.println("5" + new StringBuilder("a").append(m));
        System.out.println("6" + new StringBuffer().append(s).append(o).append(c));
        System.out.println("7" + new StringBuilder().insert(0, s).insert(0, o));
        System.out.println(String.valueOf(o) + String.join(",", s, "b", new StringBuilder("sb"), "x".repeat(400), "", "42"));
        System.out.println(String.join("-", java.util.Arrays.asList(s, "b")) + java.util.stream.Stream.of(s, "z").collect(java.util.stream.Collectors.joining("+")));
    }
}
    public static void main(String[] args) throws Exception {
        PartZ14.run(args); PartZ15.run(args); PartZ18.run(args); PartZ19.run(args);
    }
}
