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

    public static void main(String[] args) {
        System.out.println("start");
        System.out.println(Read.made);
        Write.made = 3;
        System.out.println(Call.next());
        System.out.println(Call.TABLE[1]);
        System.out.println(Made.own);
        new Made();
        System.out.println("end");
    }
}
