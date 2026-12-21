import java.lang.invoke.*;
import java.lang.reflect.*;

/** MethodHandles.Lookup.revealDirect and MethodHandleInfo.reflectAs. */
public class RevealDirectTest {
    public int add(int a, int b) { return a + b; }
    public static String hello(String s) { return "hello " + s; }
    public String name = "n";
    public RevealDirectTest() {}

    public static void main(String[] args) throws Throwable {
        MethodHandles.Lookup l = MethodHandles.lookup();
        MethodHandle m = l.findVirtual(RevealDirectTest.class, "add", MethodType.methodType(int.class, int.class, int.class));
        MethodHandleInfo i = l.revealDirect(m);
        System.out.println(i.getName() + " " + i.getMethodType() + " " + i.getReferenceKind() + " " + i.getDeclaringClass().getSimpleName());
        Method rm = i.reflectAs(Method.class, l);
        System.out.println("method " + rm.getName() + " " + rm.invoke(new RevealDirectTest(), 2, 3));
        MethodHandle s = l.findStatic(RevealDirectTest.class, "hello", MethodType.methodType(String.class, String.class));
        MethodHandleInfo si = l.revealDirect(s);
        System.out.println(si.getName() + " " + MethodHandleInfo.referenceKindToString(si.getReferenceKind()));
        System.out.println("static " + si.reflectAs(Method.class, l).invoke(null, "x"));
        MethodHandle c = l.findConstructor(RevealDirectTest.class, MethodType.methodType(void.class));
        Constructor<?> k = l.revealDirect(c).reflectAs(Constructor.class, l);
        System.out.println("ctor " + k.getParameterCount() + " " + (k.newInstance() != null));
        MethodHandle g = l.findGetter(RevealDirectTest.class, "name", String.class);
        Field f = l.revealDirect(g).reflectAs(Field.class, l);
        System.out.println("field " + f.getName() + " " + f.get(new RevealDirectTest()));
        System.out.println(l.revealDirect(m));
        MethodHandleInfo ri = l.revealDirect(l.findVirtual(Runnable.class, "run", MethodType.methodType(void.class)));
        System.out.println(ri.getReferenceKind() + " " + ri.getName() + " " + ri.isVarArgs());
        System.out.println(Modifier.isStatic(si.getModifiers()) + " " + Modifier.isStatic(i.getModifiers()) + " " + Modifier.isPublic(i.getModifiers()));
        try { l.revealDirect(MethodHandles.constant(int.class, 1)); } catch (IllegalArgumentException e) { System.out.println("iae " + e.getMessage()); }
    }
}
