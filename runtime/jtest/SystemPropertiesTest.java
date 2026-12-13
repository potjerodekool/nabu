import java.util.*;

/** System properties, the line separator and the environment: what System.initPhase1 does not set up here. */
public class SystemPropertiesTest {
    public static void main(String[] args) {
        System.out.println(System.getProperty("line.separator").length() + " " + System.lineSeparator().length());
        System.out.println(System.getProperty("file.separator") + " " + System.getProperty("path.separator"));
        System.out.println(System.getProperty("nope") + " " + System.getProperty("nope", "dflt"));
        System.out.println((System.getProperty("java.version") != null) + " " + (System.getProperty("user.dir") != null) + " " + (System.getProperty("os.name") != null));
        System.out.println(System.setProperty("my.key", "v1") + " " + System.setProperty("my.key", "v2") + " " + System.getProperty("my.key"));
        System.out.println(System.clearProperty("my.key") + " " + System.getProperty("my.key"));
        Properties p = System.getProperties();
        p.setProperty("other", "x");
        System.out.println(System.getProperty("other") + " " + (p.size() > 5) + " " + p.getProperty("file.encoding"));
        System.out.println((System.getenv("PATH") != null) + " " + System.getenv("NABU_NO_SUCH_VARIABLE"));
        String sep = System.lineSeparator();
        System.out.println(("a" + sep + "b").split(sep).length);
        // a String that starts with a control character in a concatenation
        String tab = "\t", nl = "\n";
        String c = "x" + tab + "y" + nl;
        System.out.println(c.length() + " " + (int) c.charAt(1) + " " + (tab + nl).length() + " " + String.valueOf(nl).length() + " " + Objects.toString(tab).length());
    }
}
