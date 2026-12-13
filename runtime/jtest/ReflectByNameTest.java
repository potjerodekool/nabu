import java.lang.reflect.*;

/** Reflection on a class of the program that is only named (Box.class): lookup by name, invoke, fields, constructors, Array, modifiers. */
public class ReflectByNameTest {
    public static class Box {
        public int n = 7;
        private String s = "x";
        public Box() {}
        public Box(int n) { this.n = n; }
        public int twice(int v) { return v * 2; }
        public static String hi(String w) { return "hi " + w; }
    }
    public interface Svc { String go(String s); }

    public static void main(String[] a) throws Exception {
        Class<?> c = Box.class;
        System.out.println(c.getModifiers() + "|" + Modifier.toString(c.getModifiers()));
        Method m = c.getMethod("twice", int.class);
        System.out.println(m.getName() + "|" + m.getParameterCount() + "|" + m.getReturnType().getSimpleName() + "|" + Modifier.isPublic(m.getModifiers()));
        System.out.println(m.invoke(new Box(), 21));
        System.out.println(c.getMethod("hi", String.class).invoke(null, "there"));
        Field f = c.getField("n");
        Box b = new Box(3);
        System.out.println(f.getInt(b) + "|" + f.getType().getName());
        f.setInt(b, 9);
        System.out.println(b.n);
        Constructor<?> k = c.getConstructor(int.class);
        System.out.println(((Box) k.newInstance(5)).n);
        Object arr = Array.newInstance(int.class, 3);
        Array.setInt(arr, 1, 4);
        System.out.println(Array.getLength(arr) + "|" + Array.getInt(arr, 1));
        Object strs = Array.newInstance(String.class, 2);
        Array.set(strs, 0, "q");
        System.out.println(((String[]) strs).length + "|" + Array.get(strs, 0));
        Svc p = (Svc) Proxy.newProxyInstance(ReflectByNameTest.class.getClassLoader(), new Class<?>[] { Svc.class }, (px, mm, ar) -> "proxy " + ar[0]);
        System.out.println(p.go("z"));
        System.out.println(c.getDeclaredFields().length + "|" + c.getDeclaredMethods().length + "|" + c.getDeclaredConstructors().length);
        Field pf = c.getDeclaredField("s");
        pf.setAccessible(true);
        System.out.println(pf.get(new Box()));
        try { c.getMethod("nope"); } catch (NoSuchMethodException e) { System.out.println("no such method"); }
    }
}
