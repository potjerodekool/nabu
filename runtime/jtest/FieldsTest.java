import java.lang.reflect.*;

/** Reflection on fields: static fields, and every primitive getter and setter. */
public class FieldsTest {
    public static int cnt = 5;
    public static String name = "n";
    static final long BIG = 99L;
    static double ratio = 0.5;
    static boolean on = true;
    float fl = 1.5f;
    short sh = 7;
    char ch = 'A';
    byte by = 3;
    boolean bo = true;
    double d = 2.5;
    long lg = 1L << 40;

    public static void main(String[] args) throws Exception {
        Class<?> c = FieldsTest.class;
        Field f = c.getField("cnt");
        System.out.println(f.getInt(null) + " " + f.get(null) + " " + Modifier.isStatic(f.getModifiers()));
        f.setInt(null, 7);
        System.out.println(cnt + " " + f.get(null));
        f.set(null, 11);
        System.out.println(cnt);
        Field g = c.getField("name");
        System.out.println(g.get(null));
        g.set(null, "m");
        System.out.println(name);
        Field h = c.getDeclaredField("BIG");
        h.setAccessible(true);
        System.out.println(h.getLong(null));
        Field r = c.getDeclaredField("ratio");
        System.out.println(r.getDouble(null) + " " + r.get(null));
        r.setDouble(null, 1.25);
        System.out.println(ratio);
        Field on = c.getDeclaredField("on");
        System.out.println(on.getBoolean(null) + " " + on.get(null));
        on.setBoolean(null, false);
        System.out.println(FieldsTest.on);

        FieldsTest o = new FieldsTest();
        Field fl = c.getDeclaredField("fl"), sh = c.getDeclaredField("sh"), ch = c.getDeclaredField("ch"), by = c.getDeclaredField("by");
        System.out.println(fl.getFloat(o) + " " + sh.getShort(o) + " " + ch.getChar(o) + " " + by.getByte(o) + " " + c.getDeclaredField("bo").getBoolean(o));
        System.out.println(fl.get(o) + " " + sh.get(o) + " " + ch.get(o) + " " + by.get(o));
        fl.setFloat(o, 2.5f);
        sh.setShort(o, (short) 9);
        ch.setChar(o, 'B');
        by.setByte(o, (byte) 4);
        System.out.println(o.fl + " " + o.sh + " " + o.ch + " " + o.by);
        fl.set(o, 3.5f);
        c.getDeclaredField("d").set(o, 4.5);
        System.out.println(o.fl + " " + o.d + " " + c.getDeclaredField("lg").getLong(o));
        // widening: getLong of an int, getDouble of a float and an int, getInt of a short
        System.out.println(c.getDeclaredField("sh").getInt(o) + " " + fl.getDouble(o) + " " + sh.getLong(o) + " " + by.getDouble(o) + " " + ch.getInt(o));
    }
}
