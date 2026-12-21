import java.lang.invoke.*;
import java.util.*;
import java.util.function.*;

/** StringConcatFactory called directly, the String internals that java does not open (InaccessibleObjectException), String through reflection and method handles. */
public class StringBytesTest {
    static void t(String name, Supplier<Object> s) {
        String r;
        try { Object o = s.get(); r = String.valueOf(o); }
        catch (Throwable e) { r = "EXC " + e.getClass().getName() + ": " + e.getMessage(); }
        System.out.println(name + " = " + r);
    }
    public static void main(String[] args) throws Throwable {
        MethodHandles.Lookup l = MethodHandles.lookup();
        t("makeConcatWithConstants", () -> { try { CallSite cs = StringConcatFactory.makeConcatWithConstants(l, "x", MethodType.methodType(String.class, int.class, String.class), "a\u0001b\u0001c"); return (String) cs.dynamicInvoker().invoke(5, "é"); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("makeConcatWithConstants const", () -> { try { CallSite cs = StringConcatFactory.makeConcatWithConstants(l, "x", MethodType.methodType(String.class, long.class), "n=\u0001 \u0002", "€"); return (String) cs.dynamicInvoker().invoke(7L); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("makeConcat", () -> { try { CallSite cs = StringConcatFactory.makeConcat(l, "x", MethodType.methodType(String.class, String.class, double.class, char.class)); return (String) cs.dynamicInvoker().invoke("a", 1.5, 'é'); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("concat object", () -> { try { CallSite cs = StringConcatFactory.makeConcatWithConstants(l, "x", MethodType.methodType(String.class, Object.class, boolean.class), "\u0001-\u0001"); return (String) cs.dynamicInvoker().invoke(List.of(1), true); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String(byte[],int) internals", () -> { try { var f = String.class.getDeclaredField("value"); f.setAccessible(true); return ((byte[]) f.get("héllo")).length; } catch (Throwable e) { Throwable x = e.getCause() != null ? e.getCause() : e; return x.getClass().getSimpleName(); } });
        t("String coder field", () -> { try { var f = String.class.getDeclaredField("coder"); f.setAccessible(true); return f.get("héllo") + " " + f.get("hello") + " " + f.get("€"); } catch (Throwable e) { Throwable x = e.getCause() != null ? e.getCause() : e; return x.getClass().getSimpleName(); } });
        t("String hash field", () -> { try { var f = String.class.getDeclaredField("hash"); f.setAccessible(true); String s = "hello"; s.hashCode(); return f.get(s); } catch (Throwable e) { Throwable x = e.getCause() != null ? e.getCause() : e; return x.getClass().getSimpleName(); } });
        t("String(char[]) via ctor handle", () -> { try { MethodHandle c = l.findConstructor(String.class, MethodType.methodType(void.class, char[].class)); return (String) c.invoke(new char[] {'h', 'é'}); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String.valueOf via handle", () -> { try { MethodHandle c = l.findStatic(String.class, "valueOf", MethodType.methodType(String.class, int.class)); return (String) c.invoke(42); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String.length handle", () -> { try { MethodHandle c = l.findVirtual(String.class, "length", MethodType.methodType(int.class)); return (int) c.invoke("héllo€"); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String.charAt handle", () -> { try { MethodHandle c = l.findVirtual(String.class, "charAt", MethodType.methodType(char.class, int.class)); return (char) c.invoke("héllo€", 5); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String reflection", () -> { try { return String.class.getMethod("substring", int.class, int.class).invoke("héllo", 1, 3); } catch (Throwable e) { throw new RuntimeException(e); } });
        t("String reflection ctor", () -> { try { return String.class.getConstructor(byte[].class, java.nio.charset.Charset.class).newInstance(new byte[] {104, (byte) 0xc3, (byte) 0xa9}, java.nio.charset.StandardCharsets.UTF_8); } catch (Throwable e) { throw new RuntimeException(e); } });
    }
}
