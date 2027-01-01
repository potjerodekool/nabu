import java.util.*;

/** Records (ObjectMethods bootstrap) and a switch on an enum / sealed types: the same output as the JVM. */
public class RecordTest {
    record Point(int x, int y) {}
    record Named(String name, Point at) {}
    enum Color { RED, GREEN }
    interface Shape {}
    record Sq(int s) implements Shape {}
    record Ci(int r) implements Shape {}

    static String describe(Shape s) {
        if (s instanceof Sq q) return "sq" + q.s();
        return "ci" + ((Ci) s).r();
    }

    public static void main(String[] args) {
        Point p = new Point(1, 2);
        System.out.println(p);
        System.out.println(p.equals(new Point(1, 2)) + "|" + p.equals(new Point(2, 1)));
        System.out.println(p.hashCode() == new Point(1, 2).hashCode());
        Named n = new Named("a", p);
        System.out.println(n);
        Set<Point> set = new HashSet<>(List.of(p, new Point(1, 2), new Point(3, 4)));
        System.out.println(set.size());
        Color c = Color.GREEN;
        switch (c) { case RED: System.out.println("r"); break; case GREEN: System.out.println("g"); break; }
        System.out.println(describe(new Sq(3)) + "|" + describe(new Ci(4)));
        Object o = p;
        if (o instanceof Point q) System.out.println(q.x() + q.y());

        // equals with what is not a record: these have no type name of their own in the interpreter
        for (Object other : new Object[] {"text", null, 1, 100000, 5L, 1.5, true, 'c', new int[1], new Object(), new Sq(1)}) {
            System.out.print(p.equals(other) + " ");
        }
        System.out.println();
    }
}
