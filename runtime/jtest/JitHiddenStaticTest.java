/** A static field that hides one of the same name of the superclass, written by a compiled <clinit>. */
public class JitHiddenStaticTest {
    static class Base {
        private static final String log;
        static { log = text("base"); }
        String base() { return log; }
    }
    static class Sub extends Base {
        private static final String log;
        static { log = text("sub"); }
        String sub() { return log; }
    }
    static String text(String s) { return new StringBuilder(s).reverse().toString(); }

    public static void main(String[] args) {
        System.out.println(new Base().base() + " " + text("warm"));
        Sub s = new Sub();
        System.out.println(s.sub() + " " + s.base());
    }
}
