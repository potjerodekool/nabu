import java.lang.invoke.*;
import java.util.*;
import java.util.function.*;

/** MethodHandle: find*, invoke/invokeExact/invokeWithArguments, bindTo, and the combinators insertArguments, dropArguments,
 *  filterReturnValue, filterArguments, constant, identity and guardWithTest. */
public class MethodHandlesTest {
    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    static int twice(int x) { return x * 2; }
    static long mul(long a, long b) { return a * b; }
    static String join(String a, String b) { return a + "+" + b; }
    static boolean isEven(int x) { return x % 2 == 0; }
    static String even(int x) { return "even " + x; }
    static String odd(int x) { return "odd " + x; }
    static void boom() { throw new IllegalStateException("boom"); }
    static int counter = 0;
    static void bump() { counter++; }
    static int sfield = 11;

    int base = 100;
    String label = "L";
    int add(int x) { return base + x; }
    String greet(String who) { return "hi " + who; }

    static class Pt {
        final int x, y;
        Pt(int x, int y) { this.x = x; this.y = y; }
        int sum() { return x + y; }
        public String toString() { return "Pt(" + x + "," + y + ")"; }
    }

    public static void main(String[] args) throws Throwable {
        MethodHandles.Lookup l = MethodHandles.lookup();

        MethodHandle twice = l.findStatic(MethodHandlesTest.class, "twice", MethodType.methodType(int.class, int.class));
        check("static invokeExact", (int) twice.invokeExact(21), 42);
        check("static invoke", (int) twice.invoke(4), 8);
        check("type", twice.type().toString(), "(int)int");
        check("long args", (long) l.findStatic(MethodHandlesTest.class, "mul", MethodType.methodType(long.class, long.class, long.class)).invoke(3_000_000_000L, 2L), 6_000_000_000L);
        check("two strings", (String) l.findStatic(MethodHandlesTest.class, "join", MethodType.methodType(String.class, String.class, String.class)).invoke("a", "b"), "a+b");
        check("boolean", (boolean) l.findStatic(MethodHandlesTest.class, "isEven", MethodType.methodType(boolean.class, int.class)).invoke(4), true);
        check("JDK static", (int) l.findStatic(Math.class, "max", MethodType.methodType(int.class, int.class, int.class)).invoke(3, 9), 9);
        check("parseInt", (int) l.findStatic(Integer.class, "parseInt", MethodType.methodType(int.class, String.class)).invoke("123"), 123);

        MethodHandle len = l.findVirtual(String.class, "length", MethodType.methodType(int.class));
        check("virtual on String", (int) len.invokeExact("abcd"), 4);
        check("virtual type", len.type().toString(), "(String)int");
        MethodHandle add = l.findVirtual(MethodHandlesTest.class, "add", MethodType.methodType(int.class, int.class));
        check("virtual on object", (int) add.invoke(new MethodHandlesTest(), 5), 105);
        MethodHandle listAdd = l.findVirtual(List.class, "add", MethodType.methodType(boolean.class, Object.class));
        List<String> list = new ArrayList<>();
        listAdd.invoke(list, "x");
        check("interface method", list, List.of("x"));
        MethodHandle apply = l.findVirtual(Function.class, "apply", MethodType.methodType(Object.class, Object.class));
        check("method of a lambda", apply.invoke((Function<Integer, Integer>) x -> x + 1, 41), 42);

        MethodHandle ctor = l.findConstructor(Pt.class, MethodType.methodType(void.class, int.class, int.class));
        Pt p = (Pt) ctor.invoke(3, 4);
        check("constructor", p.sum(), 7);
        check("JDK constructor", ((StringBuilder) l.findConstructor(StringBuilder.class, MethodType.methodType(void.class, String.class)).invoke("sb")).append("!").toString(), "sb!");

        MethodHandle bound = l.findVirtual(MethodHandlesTest.class, "greet", MethodType.methodType(String.class, String.class)).bindTo(new MethodHandlesTest());
        check("bindTo", (String) bound.invoke("bob"), "hi bob");
        check("bindTo type", bound.type().toString(), "(String)String");
        check("bind", (String) l.bind(new MethodHandlesTest(), "greet", MethodType.methodType(String.class, String.class)).invoke("amy"), "hi amy");

        MethodHandlesTest o = new MethodHandlesTest();
        MethodHandle getter = l.findGetter(MethodHandlesTest.class, "base", int.class);
        MethodHandle setter = l.findSetter(MethodHandlesTest.class, "base", int.class);
        setter.invoke(o, 9);
        check("getter/setter", (int) getter.invoke(o), 9);
        check("static getter", (int) l.findStaticGetter(MethodHandlesTest.class, "sfield", int.class).invoke(), 11);
        l.findStaticSetter(MethodHandlesTest.class, "sfield", int.class).invoke(12);
        check("static setter", sfield, 12);

        check("invokeWithArguments", twice.invokeWithArguments(5), 10);
        check("invokeWithArguments list", twice.invokeWithArguments(Arrays.asList(6)), 12);

        MethodHandle max = l.findStatic(Math.class, "max", MethodType.methodType(int.class, int.class, int.class));
        MethodHandle atLeast10 = MethodHandles.insertArguments(max, 0, 10);
        check("insertArguments", (int) atLeast10.invoke(3) + "|" + (int) atLeast10.invoke(30), "10|30");
        check("insertArguments type", atLeast10.type().toString(), "(int)int");
        MethodHandle ignoreFirst = MethodHandles.dropArguments(twice, 0, String.class);
        check("dropArguments", (int) ignoreFirst.invoke("ignored", 8), 16);
        check("filterReturnValue", (int) MethodHandles.filterReturnValue(len, twice).invoke("abc"), 6);
        MethodHandle filtered = MethodHandles.filterArguments(twice, 0, len);
        check("filterArguments", (int) filtered.invoke("abcd"), 8);
        check("constant", (String) MethodHandles.constant(String.class, "k").invoke(), "k");
        check("identity", (String) MethodHandles.identity(String.class).invoke("same"), "same");
        MethodHandle guard = MethodHandles.guardWithTest(
            l.findStatic(MethodHandlesTest.class, "isEven", MethodType.methodType(boolean.class, int.class)),
            l.findStatic(MethodHandlesTest.class, "even", MethodType.methodType(String.class, int.class)),
            l.findStatic(MethodHandlesTest.class, "odd", MethodType.methodType(String.class, int.class)));
        check("guardWithTest", (String) guard.invoke(4) + "|" + (String) guard.invoke(5), "even 4|odd 5");

        MethodHandle asObj = twice.asType(MethodType.methodType(Object.class, Object.class));
        check("asType", asObj.invoke((Object) 5), 10);

        java.lang.reflect.Method m = MethodHandlesTest.class.getDeclaredMethod("twice", int.class);
        check("unreflect", (int) l.unreflect(m).invoke(7), 14);

        MethodHandle bump = l.findStatic(MethodHandlesTest.class, "bump", MethodType.methodType(void.class));
        for (int i = 0; i < 3; i++) bump.invoke();
        check("void method", counter, 3);

        MethodHandle boom = l.findStatic(MethodHandlesTest.class, "boom", MethodType.methodType(void.class));
        try { boom.invoke(); System.out.println("FAIL no exception"); }
        catch (IllegalStateException e) { check("exception from the target", e.getMessage(), "boom"); }

        List<Integer> results = new ArrayList<>();
        for (int i = 0; i < 5; i++) results.add((int) twice.invoke(i));
        check("in a loop", results, List.of(0, 2, 4, 6, 8));
        Supplier<Object> viaLambda = () -> { try { return twice.invoke(10); } catch (Throwable t) { return t; } };
        check("from a lambda", viaLambda.get(), 20);
    }
}
