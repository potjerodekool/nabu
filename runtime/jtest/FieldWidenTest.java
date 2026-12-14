import java.lang.reflect.*;
public class FieldWidenTest {
    static class B { byte b = -3; short s = 300; char c = 'A'; int i = 70000; long l = 5000000000L; float f = 1.5f; double d = 2.25; boolean z = true; Integer boxed = 7; }
    static void t(String n, java.util.concurrent.Callable<Object> c) { try { System.out.println(n + " " + c.call()); } catch (Exception e) { System.out.println(n + " " + e.getClass().getSimpleName()); } }
    public static void main(String[] a) throws Exception {
        B o = new B(); String[] names = {"b","s","c","i","l","f","d","z"};
        for (String n : names) {
            Field f = B.class.getDeclaredField(n);
            t(n + ".getInt", () -> f.getInt(o)); t(n + ".getLong", () -> f.getLong(o)); t(n + ".getFloat", () -> f.getFloat(o)); t(n + ".getDouble", () -> f.getDouble(o));
            t(n + ".getShort", () -> f.getShort(o)); t(n + ".getByte", () -> f.getByte(o)); t(n + ".getChar", () -> (int) f.getChar(o)); t(n + ".getBoolean", () -> f.getBoolean(o));
        }
        Field l = B.class.getDeclaredField("l"), d = B.class.getDeclaredField("d"), i = B.class.getDeclaredField("i"), fl = B.class.getDeclaredField("f");
        t("l.setInt", () -> { l.setInt(o, -9); return o.l; }); t("d.setInt", () -> { d.setInt(o, 4); return o.d; }); t("d.setLong", () -> { d.setLong(o, 6L); return o.d; });
        t("d.setFloat", () -> { d.setFloat(o, 0.5f); return o.d; }); t("fl.setInt", () -> { fl.setInt(o, 3); return o.f; }); t("fl.setLong", () -> { fl.setLong(o, 8L); return o.f; });
        t("i.setLong", () -> { i.setLong(o, 1L); return o.i; }); t("i.setDouble", () -> { i.setDouble(o, 1.0); return o.i; }); t("l.setDouble", () -> { l.setDouble(o, 1.0); return o.l; });
        t("l.set(Integer)", () -> { l.set(o, 12); return o.l; }); t("d.set(Integer)", () -> { d.set(o, 3); return o.d; });
        t("boxed.getInt", () -> B.class.getDeclaredField("boxed").getInt(o));
        t("l.get", () -> l.get(o)); t("b.get", () -> B.class.getDeclaredField("b").get(o)); t("f.get", () -> fl.get(o));
    }
}
