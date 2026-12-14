import java.nio.charset.StandardCharsets;
import java.util.*;

/** Case mapping and character classes beyond Latin/Greek/Cyrillic, regionMatches and startsWith with an offset, strip, UTF-16. */
public class UnicodeGapsTest {
    public static void main(String[] a) throws Exception {
        String arm = "աբգ", geo = "ა", lat = "ẞḀẠǆɐ";
        System.out.println(arm.toUpperCase().equals("ԱԲԳ") + " " + (int) Character.toUpperCase('ա') + " " + (int) Character.toLowerCase('Ա'));
        System.out.println((int) Character.toUpperCase('ḁ') + " " + (int) Character.toLowerCase('Ạ') + " " + (int) Character.toUpperCase('ǆ') + " " + (int) Character.toLowerCase('Ǆ'));
        System.out.println((int) Character.toUpperCase(0x10428) + " " + (int) Character.toLowerCase(0x10400) + " " + (int) Character.toUpperCase(0x1e922));
        System.out.println(Character.isLetter('中') + " " + Character.isLetter('ก') + " " + Character.isLetter('ا') + " " + Character.isLetter('☃') + " " + Character.isLetter(0x1F600) + " " + Character.isLetter(0x20000));
        System.out.println(Character.isDigit('٣') + " " + Character.isDigit('१') + " " + Character.isDigit('１') + " " + Character.isDigit('²') + " " + Character.isLetterOrDigit('१'));
        System.out.println(Character.isUpperCase('Ա') + " " + Character.isUpperCase('Ⅰ') + " " + Character.isLowerCase('ⅰ') + " " + Character.isLowerCase('ª') + " " + Character.isLowerCase('ɐ') + " " + Character.isUpperCase('ǅ'));
        System.out.println(Character.isWhitespace(' ') + " " + Character.isWhitespace(' ') + " " + Character.isWhitespace(' ') + " " + Character.isWhitespace('　') + " " + Character.isWhitespace('\u001f') + " " + Character.isWhitespace('᠎'));
        String t = "  é 　";
        System.out.println(t.strip().length() + " " + t.stripLeading().length() + " " + t.stripTrailing().length() + " " + (int) t.strip().charAt(0) + " " + t.isBlank() + " " + " 　".isBlank() + " " + " x ".strip().length());
        String s = "abécdéef";
        System.out.println(s.startsWith("éc", 2) + " " + s.startsWith("éc", 3) + " " + s.startsWith("cd", 3) + " " + s.startsWith("é", 8) + " " + s.startsWith("", 8) + " " + s.startsWith("", 9) + " " + s.startsWith("a", -1));
        System.out.println(s.regionMatches(2, "xéc", 1, 2) + " " + s.regionMatches(true, 2, "XÉC", 1, 2) + " " + s.regionMatches(false, 2, "XÉC", 1, 2) + " " + s.regionMatches(5, "ée", 0, 2) + " " + s.regionMatches(7, "ée", 0, 2));
        byte[] b16 = "hé€".getBytes(StandardCharsets.UTF_16);
        System.out.println(Arrays.toString(b16) + " " + new String(b16, StandardCharsets.UTF_16).length() + " " + Arrays.toString("hé".getBytes(StandardCharsets.UTF_16LE)) + " " + Arrays.toString("hé".getBytes(StandardCharsets.UTF_16BE)));
        System.out.println(new String(new byte[] {(byte) 0xFF, (byte) 0xFE, 0x41, 0x00, (byte) 0xE9, 0x00}, StandardCharsets.UTF_16).length() + " " + (int) new String(new byte[] {0x41, 0x00, (byte) 0xE9, 0x00}, StandardCharsets.UTF_16LE).charAt(1) + " " + (int) new String(new byte[] {0x00, 0x41, 0x00, (byte) 0xE9}, "UTF-16BE").charAt(1) + " " + "xé".getBytes("UTF-16LE").length);
        String emoji = "a😀b";
        System.out.println(Arrays.toString(emoji.getBytes(StandardCharsets.UTF_16BE)) + " " + new String(emoji.getBytes(StandardCharsets.UTF_16LE), StandardCharsets.UTF_16LE).equals(emoji));
    }
}
