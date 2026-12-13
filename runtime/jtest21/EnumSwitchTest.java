/** Pattern switch over an enum (SwitchBootstraps.enumSwitch) and over a sealed interface with enum constants. Java 21. */
public class EnumSwitchTest {
    enum Color { RED, GREEN, BLUE }
    sealed interface Tok permits Kw, Num {}
    enum Kw implements Tok { IF, ELSE }
    record Num(int v) implements Tok {}

    static String name(Color c) {
        return switch (c) {
            case null -> "none";
            case RED -> "r";
            case Color x when x == Color.GREEN -> "g-guard";
            case Color x -> "other " + x;
        };
    }

    static String tok(Tok t) {
        return switch (t) {
            case Kw.IF -> "if";
            case Kw.ELSE -> "else";
            case Num n -> "num " + n.v();
        };
    }

    public static void main(String[] args) {
        for (Color c : new Color[] { null, Color.RED, Color.GREEN, Color.BLUE }) System.out.println(name(c));
        System.out.println(tok(Kw.IF) + "|" + tok(Kw.ELSE) + "|" + tok(new Num(4)));
    }
}
