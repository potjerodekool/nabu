/** Which classes an access of an inherited static member initializes, and in what order (JLS 12.4.1): the same output as the JVM. */
public class InheritedStaticTest {
    interface Limits {
        int[] TABLE = {4, 2};
    }

    static class Parent {
        static int made = 7;

        static {
            System.out.println("Parent");
        }

        static int next() {
            return ++made;
        }
    }

    static class Read extends Parent {
        static {
            System.out.println("Read");
        }
    }

    static class Write extends Parent {
        static {
            System.out.println("Write");
        }
    }

    static class Call extends Parent implements Limits {
        static {
            System.out.println("Call");
        }
    }

    static class Base {
        static {
            System.out.println("Base");
        }
    }

    static class Derived extends Base {
        static int own = 3;

        static {
            System.out.println("Derived");
        }
    }

    static class Made extends Derived {
        static {
            System.out.println("Made");
        }
    }

    static int mark(String name) {
        System.out.println(name);
        return 1;
    }

    /* Interfaces: with a class, those that declare a default method are initialized too (JLS 12.4.1). */
    interface Greets {
        int MARK = mark("Greets");

        default void greet() {
        }
    }

    interface Quiet extends Greets {
        int MARK = mark("Quiet");

        static void one() {
        }

        private void two() {
        }
    }

    interface Waves {
        int MARK = mark("Waves");

        default void wave() {
        }
    }

    interface Plain {
        int MARK = mark("Plain");

        void plain();
    }

    static class Greeter extends Base implements Plain, Quiet, Waves {
        static {
            System.out.println("Greeter");
        }

        @Override
        public void plain() {
        }
    }

    interface Nods extends Waves {
        int MARK = mark("Nods");

        default void nod() {
        }
    }

    public static void main(String[] args) {
        System.out.println("start");
        System.out.println(Read.made);
        Write.made = 3;
        System.out.println(Call.next());
        System.out.println(Call.TABLE[1]);
        System.out.println(Made.own);
        new Made();
        System.out.println(Nods.MARK);
        new Greeter().greet();
        System.out.println(Quiet.MARK + Plain.MARK);
        System.out.println("end");
    }
}
