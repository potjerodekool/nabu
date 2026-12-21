public class StringBuilderUnitsTest {
    static String show(CharSequence s) { StringBuilder o = new StringBuilder(); for (int i = 0; i < s.length(); i++) o.append(Integer.toHexString(s.charAt(i))).append(' '); return o.toString().trim(); }
    static StringBuilder mk() { return new StringBuilder("a\uD83D\uDE00b\u00e9"); }
    public static void main(String[] a) {
        StringBuilder b = mk(); b.deleteCharAt(1); System.out.println("dca1 " + show(b) + " " + b.length());
        b = mk(); b.deleteCharAt(2); System.out.println("dca2 " + show(b) + " " + b.length());
        b = mk(); b.delete(2, 4); System.out.println("del " + show(b));
        b = mk(); b.delete(1, 2); System.out.println("del2 " + show(b));
        b = mk(); b.setCharAt(1, 'X'); System.out.println("set1 " + show(b));
        b = mk(); b.setCharAt(2, 'Y'); System.out.println("set2 " + show(b));
        b = mk(); b.replace(2, 3, "Zz"); System.out.println("rep " + show(b));
        b = mk(); b.insert(2, "Q"); System.out.println("ins " + show(b));
        b = mk(); b.deleteCharAt(1); b.deleteCharAt(1); System.out.println("both " + show(b));
        b = mk(); b.deleteCharAt(1); b.insert(1, '\uDE00'); System.out.println("rejoin " + show(b) + " " + b.length() + " " + b.codePointAt(1));
        b = mk(); b.setCharAt(2, '\uDE01'); System.out.println("set3 " + show(b) + " " + b.codePointAt(1));
    }
}
