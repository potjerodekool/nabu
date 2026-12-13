/** Pattern switch (SwitchBootstraps.typeSwitch): type patterns, null, guards, strings, sealed types. Java 21. */
public class PatternSwitchTest {
    sealed interface Shape permits Sq, Ci {}
    record Sq(int s) implements Shape {}
    record Ci(int r) implements Shape {}
    enum Color { RED, GREEN }

    static String describe(Object o) {
        return switch (o) {
            case null -> "null";
            case Integer i when i > 10 -> "big " + i;
            case Integer i -> "int " + i;
            case String s when s.isEmpty() -> "empty";
            case String s -> "str " + s;
            case Color c -> "color " + c;
            case Sq q -> "sq " + q.s();
            default -> "other";
        };
    }

    static int area(Shape s) {
        return switch (s) {
            case Sq q -> q.s() * q.s();
            case Ci c -> 3 * c.r() * c.r();
        };
    }

    static String str(String s) {
        return switch (s) { case "a" -> "A"; case "bb" -> "BB"; default -> "?"; };
    }

    public static void main(String[] args) {
        Object[] all = { null, 5, 50, "", "hi", Color.GREEN, new Sq(3), 2.5, new Ci(1) };
        for (Object o : all) System.out.println(describe(o));
        System.out.println(area(new Sq(4)) + "|" + area(new Ci(2)));
        System.out.println(str("a") + str("bb") + str("zz"));
        Object o = new Sq(7);
        if (o instanceof Sq(int s)) System.out.println("rec " + s);
        Shape sh = new Ci(5);
        String r = switch (sh) { case Sq(int s) -> "S" + s; case Ci(int c) -> "C" + c; };
        System.out.println(r);
    }
}
