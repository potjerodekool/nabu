import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Supplier;

/* Class loaders of the program (#74): a class belongs to the loader that defined it; the names a class uses are
 * looked at through its loader; hidden classes. Compared with java. */
public class ClassLoaderTest {
    public static class Target implements Runnable {
        public static int counter;
        public void run() { counter++; }
        public String hi() { return "hi"; }
    }
    public static class Helper { public static String name() { return "helper"; } }
    public static class User implements Supplier<String> {
        public Helper field;
        public String get() { return Helper.name() + "!"; }
        public Helper make(Helper h, int x) { return h; }
        public static Helper[] arr(Helper h) { return new Helper[] { h }; }
    }

    static byte[] bytes(String name) throws Exception {
        return ClassLoaderTest.class.getResourceAsStream(name + ".class").readAllBytes();
    }

    static class Defining extends ClassLoader {
        Defining() { super(ClassLoaderTest.class.getClassLoader()); }
        Class<?> def(String n, byte[] b) { return defineClass(n, b, 0, b.length); }
    }

    static class Finding extends ClassLoader {
        final List<String> asked = new ArrayList<>();
        Finding(ClassLoader parent) { super("plugin", parent); }
        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            asked.add(name);
            if (name.equals("ClassLoaderTest$Target")) {
                try { byte[] b = bytes("ClassLoaderTest$Target"); return defineClass(name, b, 0, b.length); }
                catch (Exception e) { throw new ClassNotFoundException(name, e); }
            }
            throw new ClassNotFoundException(name);
        }
    }

    static class Isolated extends ClassLoader {
        final List<String> asked = new ArrayList<>();
        Isolated() { super(null); }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            asked.add(name);
            if (name.startsWith("ClassLoaderTest$")) {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        try { byte[] b = bytes(name); c = defineClass(name, b, 0, b.length); }
                        catch (Exception e) { throw new ClassNotFoundException(name); }
                    }
                    return c;
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    public static void main(String[] args) throws Throwable {
        // two loaders define the same class: two classes, each with its own statics
        byte[] tb = bytes("ClassLoaderTest$Target");
        Defining l1 = new Defining(), l2 = new Defining();
        Class<?> c1 = l1.def("ClassLoaderTest$Target", tb), c2 = l2.def("ClassLoaderTest$Target", tb);
        System.out.println((c1 != c2) + " " + (c1 != Target.class) + " " + c1.getName());
        System.out.println((c1.getClassLoader() == l1) + " " + (c2.getClassLoader() == l2) + " " + (Target.class.getClassLoader() == ClassLoaderTest.class.getClassLoader()));
        Object o1 = c1.getDeclaredConstructor().newInstance(), o2 = c2.getDeclaredConstructor().newInstance();
        ((Runnable) o1).run(); ((Runnable) o1).run(); ((Runnable) o2).run();
        System.out.println(c1.getField("counter").get(null) + " " + c2.getField("counter").get(null) + " " + Target.counter);
        System.out.println((o1.getClass() == c1) + " " + (o1 instanceof Target) + " " + (o1 instanceof Runnable));
        System.out.println((l1.loadClass("ClassLoaderTest$Target") == c1) + " " + (Class.forName("ClassLoaderTest$Target", true, l2) == c2));
        try { l1.def("ClassLoaderTest$Target", tb); } catch (LinkageError e) { System.out.println(e.getClass().getSimpleName()); }

        // a loader that finds classes: parent first, then findClass; name and parent
        Finding f = new Finding(ClassLoaderTest.class.getClassLoader());
        System.out.println(f.getName() + " " + (f.getParent() == ClassLoaderTest.class.getClassLoader()));
        System.out.println(f.loadClass("java.lang.String") == String.class);
        try { f.loadClass("Nope"); } catch (ClassNotFoundException e) { System.out.println("CNFE " + e.getMessage()); }
        System.out.println(f.asked);
        Class<?> p = f.loadClass("ClassLoaderTest$Target");
        System.out.println(p.getName() + " " + (p.getClassLoader() == f) + " " + p.getDeclaredConstructor().newInstance().getClass().getName());
        System.out.println(Class.forName("ClassLoaderTest$Target", false, f) == p);

        // a loader without a parent: the classes that a class uses are asked for through its loader
        Isolated iso = new Isolated();
        Class<?> u = iso.loadClass("ClassLoaderTest$User");
        @SuppressWarnings("unchecked") var s = (Supplier<String>) u.getDeclaredConstructor().newInstance();
        System.out.println(s.get());
        System.out.println(iso.asked.contains("ClassLoaderTest$Helper") + " " + iso.asked.contains("java.lang.Object"));
        Class<?> h = iso.loadClass("ClassLoaderTest$Helper");
        System.out.println((h != Helper.class) + " " + (h.getClassLoader() == iso) + " " + h.getMethod("name").invoke(null));
        System.out.println(iso.getParent());
        // the types in the descriptors of its members are the classes of that loader
        Method mk = u.getMethod("make", h, int.class);
        System.out.println((mk.getReturnType() == h) + " " + (mk.getParameterTypes()[0] == h) + " " + (u.getField("field").getType() == h)
                + " " + (u.getMethod("arr", h).getReturnType() == h.arrayType()));
        Object ho2 = h.getDeclaredConstructor().newInstance();
        System.out.println(mk.invoke(u.getDeclaredConstructor().newInstance(), ho2, 1) == ho2);

        // the context loader of a thread
        Thread t = new Thread(() -> {});
        t.setContextClassLoader(l1);
        System.out.println(t.getContextClassLoader() == l1);
        var prev = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(l2);
        System.out.println(Thread.currentThread().getContextClassLoader() == l2);
        Thread.currentThread().setContextClassLoader(prev);

        // hidden classes
        var lookup = MethodHandles.lookup().defineHiddenClass(tb, true);
        Class<?> hc = lookup.lookupClass();
        System.out.println(hc.isHidden() + " " + hc.getName().startsWith("ClassLoaderTest$Target/") + " " + (hc != Target.class));
        Object ho = hc.getDeclaredConstructor().newInstance();
        System.out.println(hc.getMethod("hi").invoke(ho) + " " + (hc.getClassLoader() == ClassLoaderTest.class.getClassLoader()));
        System.out.println((MethodHandles.lookup().defineHiddenClass(tb, true).lookupClass() != hc) + " " + Target.class.isHidden());
    }
}
