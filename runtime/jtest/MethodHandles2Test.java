import java.lang.invoke.*;
import java.util.*;

/** More method handle combinators: permute, fold, collect, catch, spread, collect into an array, asType conversions, array handles. */
public class MethodHandles2Test {
    static int sub(int a, int b) { return a - b; }
    static String cat3(String a, String b, String c) { return a + "|" + b + "|" + c; }
    static String join(String... parts) { return String.join("+", parts); }
    static int sumArr(int[] xs) { int s = 0; for (int x : xs) s += x; return s; }
    static int add3(int a, int b, int c) { return a + b + c; }
    static String stamp(String s) { return "<" + s + ">"; }
    static String body(String tag, String text) { return tag + ":" + text; }
    static int risky(String s) { return Integer.parseInt(s); }
    static int fallback(NumberFormatException e, String s) { return -1; }
    static int len(String s) { return s.length(); }
    static long twice(long x) { return x * 2; }
    static double half(double d) { return d / 2; }
    static String show(Object o) { return "obj:" + o; }
    static void noop(String s) { }
    static int addOne(int v, int i, int base) { return v + i + base; }
    static int zeroInit(int base) { return 0; }
    static int times(int base) { return base; }
    static boolean below(int v, int limit) { return v < limit; }
    static int doubleIt(int v, int limit) { return v * 2; }
    static int startOne(int limit) { return 1; }
    static int sumItems(int v, Integer item) { return v + item; }
    static int zero0(Iterable<Integer> l) { return 0; }
    static int count;
    static void bump(String s) { count++; }

    static int zero0() { return 0; }
    static int one0() { return 1; }
    static int stepI(int i) { return i + 1; }
    static int stepAcc(int i, int acc, int n) { return acc * i; }
    static boolean done(int i, int acc, int n) { return i >= n; }
    static int result(int i, int acc, int n) { return acc; }
    static void check(String what, Object got, Object want) {
        System.out.println(what + ": " + (Objects.equals(got, want) ? "ok" : "FAIL got " + got + " want " + want));
    }

    public static void main(String[] args) throws Throwable {
        MethodHandles.Lookup l = MethodHandles.lookup();
        MethodType ii_i = MethodType.methodType(int.class, int.class, int.class);
        MethodHandle sub = l.findStatic(MethodHandles2Test.class, "sub", ii_i);

        // permuteArguments: swap the two arguments
        MethodHandle swapped = MethodHandles.permuteArguments(sub, ii_i, 1, 0);
        check("permute swap", (int) swapped.invoke(10, 3), -7);
        MethodHandle cat3 = l.findStatic(MethodHandles2Test.class, "cat3", MethodType.methodType(String.class, String.class, String.class, String.class));
        MethodHandle dup = MethodHandles.permuteArguments(cat3, MethodType.methodType(String.class, String.class, String.class), 0, 1, 0);
        check("permute duplicate", (String) dup.invoke("a", "b"), "a|b|a");

        // foldArguments: the combiner's result goes in front of the arguments
        MethodHandle stamp = l.findStatic(MethodHandles2Test.class, "stamp", MethodType.methodType(String.class, String.class));
        MethodHandle body = l.findStatic(MethodHandles2Test.class, "body", MethodType.methodType(String.class, String.class, String.class));
        MethodHandle folded = MethodHandles.foldArguments(body, stamp);
        check("fold", (String) folded.invoke("x"), "<x>:x");
        MethodHandle bump = l.findStatic(MethodHandles2Test.class, "bump", MethodType.methodType(void.class, String.class));
        MethodHandle upper = l.findStatic(MethodHandles2Test.class, "stamp", MethodType.methodType(String.class, String.class));
        MethodHandle foldVoid = MethodHandles.foldArguments(upper, bump);
        check("fold void", (String) foldVoid.invoke("v") + count, "<v>1");

        // collectArguments: a filter in front of one argument
        MethodHandle collected = MethodHandles.collectArguments(stamp, 0, l.findStatic(MethodHandles2Test.class, "cat3",
                MethodType.methodType(String.class, String.class, String.class, String.class)).bindTo("p").bindTo("q"));
        check("collect", (String) collected.invoke("r"), "<p|q|r>");

        // catchException: the handler takes the exception and the arguments
        MethodHandle risky = l.findStatic(MethodHandles2Test.class, "risky", MethodType.methodType(int.class, String.class));
        MethodHandle fb = l.findStatic(MethodHandles2Test.class, "fallback", MethodType.methodType(int.class, NumberFormatException.class, String.class));
        MethodHandle safe = MethodHandles.catchException(risky, NumberFormatException.class, fb);
        check("catch ok", (int) safe.invoke("42"), 42);
        check("catch caught", (int) safe.invoke("nope"), -1);
        try { MethodHandles.catchException(l.findStatic(MethodHandles2Test.class, "len", MethodType.methodType(int.class, String.class)),
                NumberFormatException.class, MethodHandles.dropArguments(MethodHandles.constant(int.class, 0), 0, NumberFormatException.class, String.class)).invoke((String) null); check("catch other", "no exception", "NPE"); }
        catch (NullPointerException e) { check("catch other", "NPE", "NPE"); }

        // asSpreader: an array becomes the arguments
        MethodHandle add3 = l.findStatic(MethodHandles2Test.class, "add3", MethodType.methodType(int.class, int.class, int.class, int.class));
        MethodHandle spread = add3.asSpreader(int[].class, 3);
        check("spread int[]", (int) spread.invoke(new int[] { 1, 2, 3 }), 6);
        MethodHandle spreadTail = cat3.asSpreader(String[].class, 2);
        check("spread tail", (String) spreadTail.invoke("a", new String[] { "b", "c" }), "a|b|c");
        check("spread type", spread.type().toString(), "(int[])int");

        // asCollector: the arguments become an array
        MethodHandle sum = l.findStatic(MethodHandles2Test.class, "sumArr", MethodType.methodType(int.class, int[].class));
        MethodHandle collector = sum.asCollector(int[].class, 4);
        check("collector int", (int) collector.invoke(1, 2, 3, 4), 10);
        MethodHandle join = l.findStatic(MethodHandles2Test.class, "join", MethodType.methodType(String.class, String[].class));
        check("collector String", (String) join.asCollector(String[].class, 3).invoke("x", "y", "z"), "x+y+z");
        check("collector type", collector.type().toString(), "(int,int,int,int)int");

        // asType and invoke: boxing, unboxing and widening
        MethodHandle twice = l.findStatic(MethodHandles2Test.class, "twice", MethodType.methodType(long.class, long.class));
        check("widen int to long", (long) twice.invoke(21), 42L);
        check("box result", (Object) twice.invoke(5L), 10L);
        MethodHandle half = l.findStatic(MethodHandles2Test.class, "half", MethodType.methodType(double.class, double.class));
        check("widen int to double", (double) half.invoke(9), 4.5);
        check("unbox Integer", (long) twice.invoke(Integer.valueOf(7)), 14L);
        MethodHandle asObj = twice.asType(MethodType.methodType(Object.class, Object.class));
        check("asType objects", asObj.invoke((Object) Long.valueOf(4)), 8L);
        MethodHandle show = l.findStatic(MethodHandles2Test.class, "show", MethodType.methodType(String.class, Object.class));
        check("box int argument", (String) show.invoke(3), "obj:3");
        check("box double argument", (String) show.invoke(2.5), "obj:2.5");
        check("box boolean argument", (String) show.invoke(true), "obj:true");
        check("box char argument", (String) show.invoke('c'), "obj:c");

        // array handles
        MethodHandle get = MethodHandles.arrayElementGetter(int[].class);
        MethodHandle set = MethodHandles.arrayElementSetter(int[].class);
        int[] arr = new int[3];
        set.invoke(arr, 1, 9);
        check("array get/set", (int) get.invoke(arr, 1) + "," + (int) MethodHandles.arrayLength(int[].class).invoke(arr), "9,3");
        MethodHandle sget = MethodHandles.arrayElementGetter(String[].class);
        check("array of String", (String) sget.invoke(new String[] { "a", "b" }, 1), "b");

        // loop combinators
        MethodHandle loopBody = l.findStatic(MethodHandles2Test.class, "addOne", MethodType.methodType(int.class, int.class, int.class, int.class));
        MethodHandle init = l.findStatic(MethodHandles2Test.class, "zeroInit", MethodType.methodType(int.class, int.class));
        MethodHandle iters = l.findStatic(MethodHandles2Test.class, "times", MethodType.methodType(int.class, int.class));
        MethodHandle counted = MethodHandles.countedLoop(iters, init, loopBody);
        check("countedLoop", (int) counted.invoke(4), 0 + 1 + 2 + 3 + 4 * 4);
        MethodHandle winit = l.findStatic(MethodHandles2Test.class, "startOne", MethodType.methodType(int.class, int.class));
        MethodHandle pred = l.findStatic(MethodHandles2Test.class, "below", MethodType.methodType(boolean.class, int.class, int.class));
        MethodHandle dbl = l.findStatic(MethodHandles2Test.class, "doubleIt", MethodType.methodType(int.class, int.class, int.class));
        check("whileLoop", (int) MethodHandles.whileLoop(winit, pred, dbl).invoke(100), 128);
        check("doWhileLoop", (int) MethodHandles.doWhileLoop(winit, dbl, pred).invoke(1), 2);
        MethodHandle items = l.findStatic(MethodHandles2Test.class, "sumItems", MethodType.methodType(int.class, int.class, Integer.class));
        MethodHandle zinit = l.findStatic(MethodHandles2Test.class, "zero0", MethodType.methodType(int.class, Iterable.class));
        check("iteratedLoop", (int) MethodHandles.iteratedLoop(null, zinit, items).invoke(Arrays.asList(5, 6, 7)), 18);

        // throwException, zero, empty
        MethodHandle thrower = MethodHandles.throwException(int.class, IllegalStateException.class);
        try { int ignored = (int) thrower.invoke(new IllegalStateException("boom")); check("throw", "none", "boom"); }
        catch (IllegalStateException e) { check("throw", e.getMessage(), "boom"); }
        // the general loop: factorial with the counter and the product as loop variables
        MethodHandle zeroI = l.findStatic(MethodHandles2Test.class, "zero0", MethodType.methodType(int.class));
        MethodHandle oneI = l.findStatic(MethodHandles2Test.class, "one0", MethodType.methodType(int.class));
        MethodHandle stepI = l.findStatic(MethodHandles2Test.class, "stepI", MethodType.methodType(int.class, int.class));
        MethodHandle stepAcc = l.findStatic(MethodHandles2Test.class, "stepAcc", MethodType.methodType(int.class, int.class, int.class, int.class));
        MethodHandle done = l.findStatic(MethodHandles2Test.class, "done", MethodType.methodType(boolean.class, int.class, int.class, int.class));
        MethodHandle result = l.findStatic(MethodHandles2Test.class, "result", MethodType.methodType(int.class, int.class, int.class, int.class));
        MethodHandle fact = MethodHandles.loop(new MethodHandle[] { zeroI, stepI }, new MethodHandle[] { oneI, stepAcc, done, result });
        check("loop", (int) fact.invoke(5), 120);
        MethodHandle lenH = l.findVirtual(String.class, "length", MethodType.methodType(int.class));
        java.util.function.ToIntFunction<String> fn = MethodHandleProxies.asInterfaceInstance(java.util.function.ToIntFunction.class, lenH);
        check("MethodHandleProxies", fn.applyAsInt("abcd"), 4);
        check("zero int", (int) MethodHandles.zero(int.class).invoke(), 0);
        check("zero String", (String) MethodHandles.zero(String.class).invoke(), null);
        check("empty", (int) MethodHandles.empty(MethodType.methodType(int.class, String.class)).invoke("q"), 0);
    }
}
