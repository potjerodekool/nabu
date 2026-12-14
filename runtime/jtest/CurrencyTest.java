import java.io.*;
import java.text.*;
import java.util.*;
public class CurrencyTest {
    public static void main(String[] a) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(); DataOutputStream o = new DataOutputStream(bo);
        o.writeUTF("EUR"); o.writeUTF(""); o.writeUTF("héllo"); o.writeInt(77); o.writeLong(123456789012L); o.flush();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bo.toByteArray()));
        String s = in.readUTF(); System.out.println(s + " " + s.length() + " " + s.equals("EUR"));
        String t = in.readUTF(); System.out.println("[" + t + "] " + t.length());
        String u = in.readUTF(); System.out.println(u.length() + " " + (int) u.charAt(1));
        System.out.println(in.readInt() + " " + in.readLong());
        for (Locale l : new Locale[] {Locale.US, Locale.GERMANY, Locale.JAPAN, Locale.UK, Locale.FRANCE}) System.out.println(l + " " + Currency.getInstance(l).getCurrencyCode() + " " + Currency.getInstance(l).getDefaultFractionDigits());
        System.out.println(Currency.getInstance("EUR").getNumericCode() + " " + Currency.getAvailableCurrencies().size());
        try (InputStream r = CurrencyTest.class.getResourceAsStream("/CurrencyTest.class")) { System.out.println(r == null ? "null" : r.readAllBytes().length > 100); }
        System.out.println(CurrencyTest.class.getResourceAsStream("/res/nothing.txt") == null);
    }
}
