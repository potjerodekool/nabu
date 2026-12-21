import java.util.Locale;
public class TurkishCaseTest {
    static String show(String s) { StringBuilder o = new StringBuilder(); for (char c : s.toCharArray()) o.append(Integer.toHexString(c)).append(' '); return s.length() + ": " + o.toString().trim(); }
    public static void main(String[] a) {
        Locale tr = Locale.forLanguageTag("tr"), az = Locale.forLanguageTag("az-AZ"), de = Locale.GERMAN;
        for (String s : new String[] { "title INFO iğdır", "ISTANBUL", "i\u0307I\u0307x", "\u0130\u0131ß", "TITLE", "abc" }) {
            System.out.println(show(s.toUpperCase(tr)) + " | " + show(s.toLowerCase(tr)) + " | " + show(s.toUpperCase(az)) + " | " + show(s.toLowerCase(az)));
            System.out.println(show(s.toUpperCase(de)) + " | " + show(s.toLowerCase(Locale.ROOT)) + " | " + show(s.toUpperCase()));
        }
    }
}
