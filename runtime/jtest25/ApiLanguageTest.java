import java.lang.annotation.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.*;

public class ApiLanguageTest {
    interface C { Object run() throws Exception; }
    static void t(String n, C c) {
        try { System.out.println(n + " = " + c.run()); }
        catch (Throwable e) { System.out.println(n + " ! " + e.getClass().getName() + ": " + e.getMessage()); }
    }
    interface Shape { double area(); default String kind() { return "shape:" + name(); } String name(); static Shape unit() { return new Sq(1); } }
    record Sq(double s) implements Shape { public double area() { return s*s; } public String name() { return "sq"; } Sq { if (s < 0) throw new IllegalArgumentException("neg " + s); } }
    enum Op { ADD { int ap(int a,int b){return a+b;} }, MUL { int ap(int a,int b){return a*b;} }; abstract int ap(int a,int b); }
    static class Base { static StringBuilder log = new StringBuilder(); static { log.append("B "); } { log.append("bi "); } Base() { log.append("bc "); hook(); } void hook() {} }
    static class Sub extends Base { static { log.append("S "); } int x = 5; { log.append("si "); } Sub() { super(); log.append("sc" + x); } void hook() { log.append("hook" + x + " "); } }
    @Retention(RetentionPolicy.RUNTIME) @Target({ElementType.METHOD, ElementType.TYPE, ElementType.FIELD, ElementType.PARAMETER}) @interface Tag { String value() default "d"; int[] nums() default {1,2}; Class<?> type() default int.class; RetentionPolicy pol() default RetentionPolicy.CLASS; }
    @Tag("cls") static class Annotated { @Tag(nums={3}) public int f; @Tag(value="m", type=String.class, pol=RetentionPolicy.SOURCE) public void m(@Tag("p") int a) {} private static String secret(String x) { return "s" + x; } public Annotated() {} public Annotated(int i) { if (i < 0) throw new IllegalStateException("ctor"); } }
    static class Res implements AutoCloseable { final String n; static StringBuilder log = new StringBuilder(); Res(String n) { this.n = n; } public void close() throws Exception { log.append("close " + n + ";"); if (n.equals("bad")) throw new Exception("close failed"); } }
    static class MyEx extends Exception { MyEx(String m, Throwable c) { super(m, c); } }
    static <T extends Comparable<? super T>> T max(T... xs) { T m = xs[0]; for (T x : xs) if (x.compareTo(m) > 0) m = x; return m; }
    @SuppressWarnings("finally") static int fin() { try { throw new RuntimeException(); } finally { return 2; } }
    static int fin2() { int i = 1; try { return i; } finally { i = 9; } }

    public static void main(String[] args) {
        t("iface", () -> Shape.unit().kind() + Shape.unit().area() + " " + new Sq(2) + new Sq(2).equals(new Sq(2)) + new Sq(2).hashCode());
        t("compact", () -> new Sq(-1));
        t("enumbody", () -> Op.ADD.ap(2,3) + " " + Op.MUL.ap(2,3) + Op.valueOf("MUL") + Op.ADD.getClass() + Op.ADD.getDeclaringClass().getSimpleName() + Arrays.toString(Op.values()) + Op.ADD.compareTo(Op.MUL));
        t("badenum", () -> Op.valueOf("SUB"));
        t("initorder", () -> { new Sub(); return Base.log; });
        t("max", () -> max("a","c","b") + max(1,3,2));
        t("finally", () -> fin() + " " + fin2());
        t("switchstr", () -> { String s = "Ea"; int r = switch (s) { case "FB" -> 1; case "Ea" -> 2; default -> 3; }; outer: for (int i = 0;; i++) { for (int j = 0; j < 10; j++) { if (i*j > 6) { r = r*100 + i*10 + j; break outer; } } } return r; });
        t("twr", () -> { try (Res a = new Res("a"); Res b = new Res("bad")) { throw new RuntimeException("body"); } catch (Exception e) { return e.getMessage() + " " + e.getSuppressed()[0].getMessage() + " " + Res.log; } });
        t("cause", () -> { Exception e = new MyEx("top", new ArithmeticException("root")); return e + " | " + e.getCause() + " | " + e.getLocalizedMessage(); });
        t("uncheckedctor", () -> new RuntimeException(new Exception("x")).getMessage());
        t("div", () -> 1/0);
        t("arraycast", () -> { Object o = "s"; return (Integer) o; });
        t("multi", () -> { int[][] m = new int[3][4]; m[2][3] = 5; long[][][] q = new long[2][2][]; return Arrays.deepToString(m) + Arrays.deepToString(q) + m.getClass().getSimpleName() + m.clone().length; });
        t("lambdas", () -> { Function<Integer,Integer> f = x -> x+1; Function<Integer,Integer> g = f.andThen(x -> x*2).compose(x -> x*x); Supplier<List<String>> s = ArrayList::new; BiFunction<String,Integer,Character> at = String::charAt; UnaryOperator<String> up = String::toUpperCase; IntBinaryOperator m = Math::max; IntFunction<int[]> mk = int[]::new; Predicate<String> p = "x"::equals; return g.apply(3) + " " + s.get() + at.apply("abc",1) + up.apply("q") + m.applyAsInt(2,9) + mk.apply(3).length + p.negate().test("x") + Function.<Integer>identity().apply(4) + Predicate.not(p).test("y"); });
        t("anon", () -> { int[] n = {0}; Runnable r = new Runnable() { int c = 10; public void run() { n[0] += c++; } }; r.run(); r.run(); return n[0] + " " + r.getClass().getName() + " " + r.getClass().isAnonymousClass() + r.getClass().getEnclosingClass(); });
        t("local", () -> { record P(int a, String b) {} enum E { X, Y } interface I { int v(); } I i = () -> 3; return new P(1,"z") + " " + E.Y + i.v(); });
        t("pattern", () -> { Object o = new Sq(3); if (o instanceof Sq(var s) && s > 2) return switch (o) { case Sq q when q.s() > 5 -> "big"; case Sq(double d) -> "sq " + d; default -> "?"; }; return "no"; });
        t("nullswitch", () -> { String s = null; switch (s) { case "a": return 1; default: return 2; } });
        t("interp", () -> { char c = 'a'; c += 2; byte b = 127; b++; int i = Integer.MAX_VALUE; i++; long l = 1L << 63; return "" + c + b + " " + i + " " + l + " " + (-17 >> 2) + " " + (-17 >>> 28) + " " + (-17 / 4) + " " + (-17 % 4) + " " + (c + 1) + (char)(c+1) + 1 + 2 + " " + (1.0f * 16777217); });
        t("annotcls", () -> Annotated.class.getAnnotation(Tag.class).value());
        t("annotfield", () -> Arrays.toString(Annotated.class.getField("f").getAnnotation(Tag.class).nums()) + Annotated.class.getField("f").getAnnotation(Tag.class).value());
        t("annotm", () -> { Method m = Annotated.class.getMethod("m", int.class); Tag g = m.getAnnotation(Tag.class); return g.value() + g.type() + g.pol() + ((Tag) m.getParameterAnnotations()[0][0]).value() + m.isAnnotationPresent(Tag.class) + m.getAnnotations().length; });
        t("mods", () -> { Method m = Annotated.class.getDeclaredMethod("secret", String.class); m.setAccessible(true); return Modifier.toString(m.getModifiers()) + " " + m.invoke(null, "y") + m.getReturnType().getSimpleName() + m.getParameterCount() + m.getName(); });
        t("ctor", () -> Annotated.class.getConstructor(int.class).newInstance(-1));
        t("ctormsg", () -> { try { Annotated.class.getConstructor(int.class).newInstance(-1); return 0; } catch (InvocationTargetException e) { return e.getCause(); } });
        t("nomethod", () -> Annotated.class.getMethod("zz"));
        t("nofield", () -> Annotated.class.getDeclaredField("zz"));
        t("noclass", () -> Class.forName("no.such.Cls"));
        t("forname", () -> Class.forName("java.util.ArrayList").getDeclaredConstructor().newInstance() + " " + Class.forName("[I").getSimpleName() + Class.forName("ApiLanguageTest$Sq").isRecord() + Arrays.toString(Sq.class.getRecordComponents()));
        t("classinfo", () -> Sq.class.getName() + " " + Sq.class.getSimpleName() + " " + Sq.class.getCanonicalName() + " " + Sq.class.getSuperclass() + " " + Arrays.toString(Sq.class.getInterfaces()) + Shape.class.isInterface() + Op.class.isEnum() + Modifier.isStatic(Sq.class.getModifiers()) + Modifier.isFinal(Sq.class.getModifiers()) + " " + Map.Entry.class.getName() + " " + int[][].class.getName() + " " + String[].class.getCanonicalName() + Shape.class.isAssignableFrom(Sq.class) + Sq.class.getEnclosingClass().getName() + Sq.class.getPackageName().isEmpty());
        t("arrayrefl", () -> { Object a = java.lang.reflect.Array.newInstance(int.class, 3); java.lang.reflect.Array.setInt(a, 1, 5); return java.lang.reflect.Array.getLength(a) + " " + java.lang.reflect.Array.get(a, 1) + a.getClass().getComponentType(); });
        t("generic", () -> { Field f = Holder.class.getDeclaredField("m"); return f.getGenericType() + " " + f.getType().getName(); });
        t("tostr", () -> new Object(){}.getClass().getSuperclass().getSimpleName() + " " + new int[0].getClass().getName() + " " + Thread.currentThread().getName() + " " + Integer.TYPE + " " + void.class);
        t("clone", () -> { int[] a = {1,2}; int[] b = a.clone(); b[0] = 7; return a[0] + b[0]; });
        t("intern", () -> { String a = "ab", b = new String("ab"); return (a == b) + " " + (a == b.intern()) + (Integer.valueOf(127) == Integer.valueOf(127)) + (Integer.valueOf(128).equals(128)); });
    }
    static class Holder { Map<String, List<? extends Number>[]> m; }
}
