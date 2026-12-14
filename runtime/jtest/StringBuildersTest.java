import java.io.*;

/** StringBuilder and StringBuffer: the methods beyond append/insert/delete, and the readers that use them. */
public class StringBuildersTest {
    public static void main(String[] args) throws Exception {
        StringBuilder b = new StringBuilder(50);
        char[] c = { 'h', 'i', '!' };
        b.append(c).append(c, 1, 2);
        System.out.println(b.length() + " " + b);
        b = new StringBuilder("hello");
        b.setCharAt(0, 'H');
        b.replace(1, 3, "EY");
        System.out.println(b + " " + b.substring(2) + " " + b.substring(1, 3) + " " + b.indexOf("l", 2) + " " + b.lastIndexOf("l") + " " + b.lastIndexOf("l", 2));
        b = new StringBuilder((CharSequence) "xyz");
        b.appendCodePoint(65).insert(0, 5).insert(1, '-').insert(2, 7L).insert(3, true).insert(4, (Object) "o");
        b.append(new StringBuilder("Q"));
        System.out.println(b + " " + b.isEmpty() + " " + b.compareTo(new StringBuilder("a")) + " " + b.codePointAt(1));
        char[] dst = new char[4];
        b.getChars(1, 4, dst, 1);
        System.out.println(new String(dst, 1, 3) + " " + b.subSequence(0, 2));
        try { b.setCharAt(99, 'x'); } catch (IndexOutOfBoundsException e) { System.out.println("ioobe"); }
        try { b.insert(99, "x"); } catch (IndexOutOfBoundsException e) { System.out.println("ioobe2"); }

        StringBuffer f = new StringBuffer("a");
        f.append(1).append("z").append('c').append(2.5).append(true).append(9L);
        f.insert(0, "<").insert(1, 4);
        f.setCharAt(0, '[');
        f.deleteCharAt(1).replace(0, 1, "((");
        System.out.println(f + " " + f.length() + " " + f.indexOf("z") + " " + f.charAt(3) + " " + new StringBuffer(f).reverse());

        String t = "a,b,,c,b";
        System.out.println(t.indexOf(',', 2) + " " + t.indexOf("b", 3) + " " + t.lastIndexOf(',', 4) + " " + t.lastIndexOf("b", 6) + " " + t.startsWith("b", 2) + " " + t.indexOf('z', 0));
        BufferedReader r = new BufferedReader(new StringReader("one\ntwo\nthree"));
        String line;
        while ((line = r.readLine()) != null) System.out.println("line " + line);
        BufferedReader r2 = new BufferedReader(new StringReader("last without newline"));
        System.out.println(r2.readLine() + "|" + r2.readLine());
    }
}
