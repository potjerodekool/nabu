import java.lang.invoke.*;
import static java.lang.invoke.MethodType.methodType;

/** The argument checks of MethodHandles.loop: the same IllegalArgumentException (and message) as java for clauses that do not fit together. */
public class LoopChecksTest {
    static int zero() { return 0; }
    static int zeroS(String s) { return 0; }
    static int stepS(String s) { return 0; }
    static boolean doneS(String s) { return true; }
    static int resultStr(String s) { return 0; }
    static int zeroA(int a) { return 0; }
    static int stepI(int v) { return v + 1; }
    static int stepIA(int v, int a) { return v + a; }
    static int stepIS(int v, String s) { return v + s.length(); }
    static long stepL(long v) { return v + 1; }
    static boolean doneI(int v) { return v > 5; }
    static boolean doneIA(int v, int a) { return v > a; }
    static boolean doneIS(int v, String s) { return v > s.length(); }
    static int predInt(int v) { return v; }
    static int resultI(int v) { return v; }
    static int resultIA(int v, int a) { return v; }
    static long resultL(int v) { return v; }
    static String resultS(int v) { return "" + v; }
    static void tick(int v) { }

    static MethodHandle h(String n, Class<?> r, Class<?>... p) throws Exception {
        return MethodHandles.lookup().findStatic(LoopChecksTest.class, n, methodType(r, p));
    }
    static void run(String name, MethodHandle[]... clauses) {
        try {
            MethodHandle m = MethodHandles.loop(clauses);
            System.out.println(name + " ok " + m.type());
        } catch (IllegalArgumentException | NullPointerException e) {
            System.out.println(name + " " + e.getClass().getSimpleName() + ": " + e.getMessage().replace(LoopChecksTest.class.getName(), "T"));
        }
    }
    public static void main(String[] args) throws Exception {
        MethodHandle zero = h("zero", int.class), zeroA = h("zeroA", int.class, int.class);
        MethodHandle stepI = h("stepI", int.class, int.class), stepIA = h("stepIA", int.class, int.class, int.class), stepIS = h("stepIS", int.class, int.class, String.class);
        MethodHandle stepL = h("stepL", long.class, long.class);
        MethodHandle doneI = h("doneI", boolean.class, int.class), doneIA = h("doneIA", boolean.class, int.class, int.class), doneIS = h("doneIS", boolean.class, int.class, String.class);
        MethodHandle predInt = h("predInt", int.class, int.class);
        MethodHandle resI = h("resultI", int.class, int.class), resIA = h("resultIA", int.class, int.class, int.class), resL = h("resultL", long.class, int.class), resS = h("resultS", String.class, int.class);
        MethodHandle tick = h("tick", void.class, int.class);

        run("fine", new MethodHandle[] { zero, stepI, doneI, resI });
        run("with arg", new MethodHandle[] { zeroA, stepIA, doneIA, resIA });
        run("init step return", new MethodHandle[] { zero, stepL, doneI, resI });
        run("pred not boolean", new MethodHandle[] { zero, stepI, predInt, resI });
        run("fini types", new MethodHandle[] { zero, stepI, doneI, resI }, new MethodHandle[] { zero, stepI, doneI, resL });
        run("fini string", new MethodHandle[] { zero, stepI, doneI, resS });
        run("init params", new MethodHandle[] { zeroA, stepIA, doneIA, resIA }, new MethodHandle[] { h("zeroA", int.class, int.class), stepIS, doneIS, resI });
        run("step params", new MethodHandle[] { zeroA, stepIA, doneIA, resIA }, new MethodHandle[] { zeroA, stepIS, doneIA, resIA });
        run("pred params", new MethodHandle[] { zeroA, stepIA, doneIS, resIA });
        run("fini params", new MethodHandle[] { zeroA, stepIA, doneIA, resI });
        run("no pred", new MethodHandle[] { zero, stepI, null, resI });
        run("five", new MethodHandle[] { zero, stepI, doneI, resI, null });
        run("empty", new MethodHandle[0][]);
        run("null clause", new MethodHandle[][] { null });
        run("void var", new MethodHandle[] { null, tick, doneI, null });
        run("only pred", new MethodHandle[] { null, null, doneI, null });
        run("step only", new MethodHandle[] { null, stepI, doneI, resI });
        run("two vars", new MethodHandle[] { zero, stepI, null, null }, new MethodHandle[] { zero, stepI, doneI, resI });
        MethodHandle zeroS = h("zeroS", int.class, String.class);
        run("init lists", new MethodHandle[] { zeroA, stepIA, doneIA, resIA }, new MethodHandle[] { zeroS, stepIS, doneIS, resI });
        run("init prefix", new MethodHandle[] { zero, stepI, doneI, resI }, new MethodHandle[] { zeroA, stepIA, doneIA, resIA });
        run("init longer", new MethodHandle[] { zeroA, stepIA, doneIA, resIA }, new MethodHandle[] { zero, stepI, null, null });
        run("step wrong var", new MethodHandle[] { zero, stepL, doneI, resI });
        run("step first not var", new MethodHandle[] { zero, h("stepS", int.class, String.class), doneI, resI });
        run("pred first not var", new MethodHandle[] { zero, stepI, h("doneS", boolean.class, String.class), resI });
        run("fini first not var", new MethodHandle[] { zero, stepI, doneI, h("resultStr", int.class, String.class) });
        run("two preds one fini", new MethodHandle[] { zero, stepI, doneI, null }, new MethodHandle[] { zero, stepI, doneI, resS });
        run("short step", new MethodHandle[] { zero, stepI, doneI, resI }, new MethodHandle[] { zeroA, tick, null, null });
    }
}
