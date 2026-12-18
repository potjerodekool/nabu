import java.util.*;
import java.security.PrivilegedAction;

public class JitClinitCatchTest {
    static class Boom extends RuntimeException { Boom(String m) { super(m); } }

    static class Mgr {
        static final Set<String> SPEC;
        static final int N;
        static {
            Set<String> s = new LinkedHashSet<>();
            if (enabled()) {
                s.add(Fx.NAME);
            }
            s.add("a");
            s.add("b");
            for (String x : new String[] {"c", "d"}) s.add(x);
            SPEC = Collections.unmodifiableSet(s);
            N = s.size();
        }
        private static boolean enabled() {
            if (forcedOff()) return false;
            return present();
        }
        private static boolean forcedOff() {
            return (Boolean) run(new PrivilegedAction<Boolean>() {
                public Boolean run() { return Boolean.getBoolean("nope"); }
            });
        }
        private static boolean present() {
            try {
                run(new PrivilegedAction<Object>() {
                    public Object run() { throw new Boom("missing"); }
                });
                return true;
            } catch (Boom e) {
                return false;
            }
        }
        private static <T> T run(PrivilegedAction<T> a) {
            if (System.getSecurityManager() != null) return null;
            return a.run();
        }
    }

    static class Fx {
        static final String NAME = Object.class.getTypeParameters()[0].getName();
    }

    interface Const { String K = new String("konst"); int[] ARR = new int[] {1, 2, 3}; }
    static class Base { static String bs = "base-static"; }
    static class Impl extends Base implements Const {
        // getstatic Impl.K / Impl.bs name fields that are declared in the interface and in the superclass
        static String get(int i) { return Impl.K + Impl.bs + Impl.ARR[i % 3]; }
    }

    public static void main(String[] args) {
        String all = "";
        for (int i = 0; i < 20; i++) all += Impl.get(i).length();
        System.out.println(all);
        System.out.println(Impl.get(1));
        System.out.println(Mgr.SPEC + " " + Mgr.N);
    }
}
