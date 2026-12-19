import java.io.*;
import java.util.*;
public class SerializationTest {
    static class Base { int b = 7; }
    static class P extends Base implements Serializable { int x = 3; String s = "hi"; transient int t = 9; long l = 1L << 40; double d = 2.5; float f = 1.5f; char c = 'q'; boolean z = true; byte y = -3; short h = -300; Integer boxed = -5; int[] arr = {1, 2}; P next; }
    static class Single implements Serializable { static final Single ONE = new Single(); private Object readResolve() { return ONE; } }
    static class W implements Serializable { transient int v; private void writeObject(ObjectOutputStream o) throws IOException { o.defaultWriteObject(); o.writeInt(v); } private void readObject(ObjectInputStream i) throws IOException, ClassNotFoundException { i.defaultReadObject(); v = i.readInt() + 1; } }
    record R(int a, String b) implements Serializable {}
    enum E { A, B }
    static Object round(Object o) throws Exception {
        var bo = new ByteArrayOutputStream();
        try (var os = new ObjectOutputStream(bo)) { os.writeObject(o); }
        System.out.println("bytes " + bo.size());
        return new ObjectInputStream(new ByteArrayInputStream(bo.toByteArray())).readObject();
    }
    static void t(Object o) {
        try {
            Object r = round(o);
            if (r instanceof P p) System.out.println(p.b + " " + p.x + " " + p.s + " " + p.t + " " + p.l + " " + p.d + " " + p.f + " " + p.c + " " + p.z + " " + p.y + " " + p.h + " " + p.boxed + " " + p.arr[1] + " " + (p.next == p));
            else if (r instanceof W w) System.out.println("W " + w.v);
            else if (r instanceof Single) System.out.println(r == Single.ONE);
            else System.out.println(r + " " + r.equals(o) + " " + r.getClass().getSimpleName());
        } catch (Exception e) { System.out.println(e); }
    }
    static void handles() throws Throwable {   /* the type of a handle asked for before the program names a MethodType */
        var get = java.lang.invoke.MethodHandles.arrayElementGetter(Object[].class);
        System.out.println(get.type());
        System.out.println(java.lang.invoke.MethodHandles.insertArguments(get, 1, 0).type());
    }
    public static void main(String[] args) throws Throwable {
        handles();
        for (Class<?> c : new Class<?>[] {byte[].class, int[][].class, String[].class}) {
            System.out.println(c.descriptorString() + " " + c.getModifiers() + " " + ObjectStreamClass.lookup(c).getSerialVersionUID());
        }
        t("abc"); t(E.B); t(7L); t(2.5); t(1.5f); t(42); t(0); t(-42); t(true); t('x'); t((byte) -1); t((short) -2);
        P p = new P(); p.next = p; t(p);
        t(new Single()); W w = new W(); w.v = 4; t(w);
        t(new ArrayList<>(List.of("a", "b")));
        t(new ArrayList<>(List.of(1, -2, 0)));
        t(new LinkedList<>(List.of("x")));
        t(new HashMap<>(Map.of("k", 1)));
        t(new TreeMap<>(Map.of("k", "v")));
        t(new HashSet<>(Set.of("h")));
        t(new R(1, "r"));
        t(List.of("imm"));
        t(java.math.BigInteger.TEN.pow(30));
        t(new java.math.BigDecimal("3.14"));
        t(java.time.LocalDate.of(2026, 1, 2));
    }
}
